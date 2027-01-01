#define _GNU_SOURCE
#include <jni.h>
#include <sys/timerfd.h>
#include <sys/select.h>
#include <sys/socket.h>
#include <sys/eventfd.h>
#include <sys/inotify.h>
#include <linux/netlink.h>
#include <poll.h>
#include <pthread.h>
#include <time.h>
#include <unistd.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <errno.h>
#include <limits.h>

#ifdef __ANDROID__
#include <sys/syscall.h>
// No loader subprocess can finish installing after the watched recorder has died.
JNIEXPORT jint JNICALL Java_cn_astriafr_acobattery_daemon_AdvancedChargeModule_loadImage(
    JNIEnv *env,jclass cls,jbyteArray image,jstring owner) {
    (void)cls;
    jsize size=(*env)->GetArrayLength(env,image);
    if(size<64||size>(2<<20))return EINVAL;
    const char *token=(*env)->GetStringUTFChars(env,owner,NULL);
    if(!token)return ENOMEM;
    char args[40];
    int valid=strlen(token)==32&&strspn(token,"0123456789abcdef")==32;
    if(valid)snprintf(args,sizeof(args),"owner=%s",token);
    (*env)->ReleaseStringUTFChars(env,owner,token);
    if(!valid)return EINVAL;
    jbyte *bytes=(*env)->GetByteArrayElements(env,image,NULL);
    if(!bytes)return ENOMEM;
    int result=syscall(__NR_init_module,bytes,(unsigned long)size,args)==0?0:errno;
    (*env)->ReleaseByteArrayElements(env,image,bytes,JNI_ABORT);
    return result;
}
#endif

enum {
    WAIT_TIMER=1, WAIT_POWER=2, WAIT_SIGNAL=4, WAIT_MODULE=8, WAIT_SUPPLIES_CHANGED=16,
    WAIT_POWER_LOST=32, WAIT_SIGNAL_LOST=64, WAIT_MODULE_LOST=128, WAIT_ALARM_LOST=256, WAIT_TIMER_LOST=512,
    WAIT_INPUT_ACTIVE=1024, WAIT_POLL_FAILED=2048, WAIT_DISCHARGE=4096
};

static int timer=-1, alarm_fd=-1, events=-1, notify=-1, module_events=-1;
// Only the collector touches the paired descriptors. Probes run in a separate process.
static int unlock_fd=-1;
static const char *held_name;
static pthread_mutex_t notify_lock=PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t error_lock=PTHREAD_MUTEX_INITIALIZER;
static char wait_errors[4096];
static void disable_fd(int *fd);
static void wait_error(const char *operation,int number) {
    char message[128];
    const char *text=strerror_r(number,message,sizeof(message));
    pthread_mutex_lock(&error_lock);
    size_t used=strlen(wait_errors);
    if(used<sizeof(wait_errors)-1)snprintf(wait_errors+used,sizeof(wait_errors)-used,"%s: errno=%d (%s)\n",operation,number,text?text:"unknown");
    pthread_mutex_unlock(&error_lock);
}
static int open_node(const char *path) {
    int fd;
    do{fd=open(path,O_WRONLY|O_CLOEXEC);}while(fd<0&&errno==EINTR);
    return fd;
}
static int write_node(int fd,const char *value) {
    size_t length=strlen(value);
    ssize_t n;
    do{n=write(fd,value,length);}while(n<0&&errno==EINTR);
    int error=n<0?errno:n==(ssize_t)length?0:EIO;
    close(fd);
    return error;
}
JNIEXPORT jint JNICALL Java_cn_astriafr_acobattery_daemon_Main_kernelHold(JNIEnv *env,jclass cls,jlong timeout_ms,jboolean probe) {
    (void)env;(void)cls;
    if(timeout_ms<1||timeout_ms>10000)return EINVAL;
    if(unlock_fd>=0)return EBUSY;
    // Do not acquire a lock whose release node cannot even be opened.
    int release=open_node("/sys/power/wake_unlock");
    if(release<0)return errno;
    int fd=open_node("/sys/power/wake_lock");
    if(fd<0){int error=errno;close(release);return error;}
    const char *name=probe?"aco_battery_probe":"aco_battery_app";
    char value[64];
    snprintf(value,sizeof(value),"%s %lld",name,(long long)timeout_ms*1000000LL);
    int error=write_node(fd,value);
    if(error){close(release);return error;}
    held_name=name;
    unlock_fd=release;
    return 0;
}
JNIEXPORT jint JNICALL Java_cn_astriafr_acobattery_daemon_Main_kernelRelease(JNIEnv *env,jclass cls) {
    (void)env;(void)cls;
    if(unlock_fd<0)return 0;
    int fd=unlock_fd;
    unlock_fd=-1;
    return write_node(fd,held_name);
}
JNIEXPORT jint JNICALL Java_cn_astriafr_acobattery_daemon_Main_waitCapabilities(JNIEnv *env,jclass cls) {
    (void)env;(void)cls;
    pthread_mutex_lock(&notify_lock);
    int has_notify=notify>=0;
    pthread_mutex_unlock(&notify_lock);
    return (alarm_fd>=0?1:0)|(events>=0?2:0)|(timer>=0||alarm_fd>=0?8:0)|(has_notify?16:0);
}
JNIEXPORT jint JNICALL Java_cn_astriafr_acobattery_daemon_Main_initWait(JNIEnv *env,jclass cls,jboolean allow_hold) {
    (void)env;(void)cls;
    pthread_mutex_lock(&error_lock);
    wait_errors[0]=0;
    pthread_mutex_unlock(&error_lock);
    if(timer>=0)disable_fd(&timer);
    if(alarm_fd>=0)disable_fd(&alarm_fd);
    if(events>=0)disable_fd(&events);
    pthread_mutex_lock(&notify_lock);
    if(notify>=0)disable_fd(&notify);
    pthread_mutex_unlock(&notify_lock);
    timer=timerfd_create(CLOCK_BOOTTIME,TFD_CLOEXEC|TFD_NONBLOCK);
    if(timer<0)wait_error("timerfd_create(CLOCK_BOOTTIME)",errno);
    alarm_fd=timerfd_create(CLOCK_BOOTTIME_ALARM,TFD_CLOEXEC|TFD_NONBLOCK);
    if(alarm_fd<0)wait_error("timerfd_create(CLOCK_BOOTTIME_ALARM)",errno);
    else if(allow_hold){
        // Verify CAP_WAKE_ALARM without leaving an alarm armed during initialization.
        struct itimerspec test={.it_value={.tv_sec=60}},disarmed={0};
        if(timerfd_settime(alarm_fd,0,&test,NULL)<0||timerfd_settime(alarm_fd,0,&disarmed,NULL)<0){
            wait_error("timerfd_settime(CLOCK_BOOTTIME_ALARM)",errno);
            disable_fd(&alarm_fd);
        }
    }
    int next_notify=eventfd(0,EFD_CLOEXEC|EFD_NONBLOCK);
    if(next_notify<0)wait_error("eventfd",errno);
    pthread_mutex_lock(&notify_lock);
    notify=next_notify;
    pthread_mutex_unlock(&notify_lock);
    events=socket(AF_NETLINK,SOCK_DGRAM|SOCK_CLOEXEC|SOCK_NONBLOCK,NETLINK_KOBJECT_UEVENT);
    if(events<0)wait_error("socket(NETLINK_KOBJECT_UEVENT)",errno);
    if(events>=0) {
        struct sockaddr_nl address={0};address.nl_family=AF_NETLINK;address.nl_pid=getpid();address.nl_groups=1;
        if(bind(events,(struct sockaddr*)&address,sizeof(address))<0){wait_error("bind(NETLINK_KOBJECT_UEVENT)",errno);close(events);events=-1;}
    }
    return Java_cn_astriafr_acobattery_daemon_Main_waitCapabilities(env,cls);
}
JNIEXPORT jstring JNICALL Java_cn_astriafr_acobattery_daemon_Main_waitDiagnostics(JNIEnv *env,jclass cls) {
    (void)cls;
    char snapshot[sizeof(wait_errors)];
    pthread_mutex_lock(&error_lock);
    snprintf(snapshot,sizeof(snapshot),"%s",wait_errors);
    pthread_mutex_unlock(&error_lock);
    return (*env)->NewStringUTF(env,snapshot);
}
JNIEXPORT void JNICALL Java_cn_astriafr_acobattery_daemon_Main_interruptWait(JNIEnv *env,jclass cls) {
    (void)env;(void)cls;uint64_t count=1;
    pthread_mutex_lock(&notify_lock);
    if(notify>=0) {ssize_t result;do {result=write(notify,&count,sizeof(count));} while(result<0&&errno==EINTR);}
    pthread_mutex_unlock(&notify_lock);
}
JNIEXPORT jboolean JNICALL Java_cn_astriafr_acobattery_daemon_Main_watchModule(JNIEnv *env,jclass cls,jstring path) {
    (void)cls;
    if(!path)return JNI_FALSE;
    const char *directory=(*env)->GetStringUTFChars(env,path,NULL);
    if(!directory)return JNI_FALSE;
    if(module_events>=0)disable_fd(&module_events);
    module_events=inotify_init1(IN_CLOEXEC|IN_NONBLOCK);
    if(module_events<0)wait_error("inotify_init1",errno);
    if(module_events>=0&&inotify_add_watch(module_events,directory,IN_CREATE|IN_MOVED_TO|IN_ATTRIB|IN_DELETE_SELF|IN_MOVE_SELF)<0) {
        wait_error("inotify_add_watch",errno);
        close(module_events);module_events=-1;
    }
    (*env)->ReleaseStringUTFChars(env,path,directory);
    return module_events>=0?JNI_TRUE:JNI_FALSE;
}
static void disable_fd(int *fd) {
    close(*fd);
    *fd=-1;
}

static int arm_timer(int *fd,int64_t deadline,int lost) {
    if(*fd<0)return 0;
    struct itimerspec spec={0};
    if(deadline!=INT64_MAX){
        if(deadline<1)deadline=1;
        spec.it_value.tv_sec=deadline/1000;
        spec.it_value.tv_nsec=(deadline%1000)*1000000;
    }
    if(timerfd_settime(*fd,TFD_TIMER_ABSTIME,&spec,NULL)==0)return 0;
    disable_fd(fd);
    return lost;
}

static int remaining_timeout(int64_t deadline) {
    if(deadline==INT64_MAX)return -1;
    struct timespec now;
    if(clock_gettime(CLOCK_BOOTTIME,&now)<0)return 1000;
    int64_t remaining=deadline-((int64_t)now.tv_sec*1000+now.tv_nsec/1000000);
    return remaining>INT_MAX?INT_MAX:remaining>0?(int)remaining:0;
}

static int power_event(const char *message,size_t length) {
    int power=0,topology=0,online_seen=0,online=0,charging=0,remove=0,device_scope=0;
    for(size_t i=0;i<length;){
        const char *field=message+i;
        size_t size=strnlen(field,length-i);
        if(size==length-i)break;
        if(!strcmp(field,"SUBSYSTEM=power_supply")||!strcmp(field,"SUBSYSTEM=oplus_chg")||
            (!strncmp(field,"DEVPATH=",8)&&(strstr(field,"/power_supply/")||strstr(field,"/oplus_chg/"))))power=1;
        if(!strcmp(field,"ACTION=add")||!strcmp(field,"ACTION=remove")||!strcmp(field,"ACTION=move"))topology=1;
        if(!strncmp(field,"POWER_SUPPLY_ONLINE=",20)){
            online_seen=1;
            online=!strcmp(field+20,"1")||!strcmp(field+20,"2");
        }
        if(!strcmp(field,"POWER_SUPPLY_STATUS=Charging"))charging=1;
        if(!strcmp(field,"ACTION=remove"))remove=1;
        if(!strcmp(field,"POWER_SUPPLY_SCOPE=Device"))device_scope=1;
        i+=size+1;
    }
    // Full alone may persist after unplug; an explicitly offline/invalid ONLINE wins over stale status.
    int active=!remove&&!device_scope&&(online_seen?online:charging);
    return power?(WAIT_POWER|(topology?WAIT_SUPPLIES_CHANGED:0)|(active?WAIT_INPUT_ACTIVE:0)):0;
}

static int power_events(short ready) {
    if(ready&(POLLHUP|POLLNVAL)){
        disable_fd(&events);
        return WAIT_POWER_LOST|WAIT_POWER|WAIT_SUPPLIES_CHANGED;
    }
    int result=0;
    if(ready&POLLERR){
        int error=0;
        socklen_t size=sizeof(error);
        if(getsockopt(events,SOL_SOCKET,SO_ERROR,&error,&size)<0||error!=ENOBUFS){
            disable_fd(&events);
            return WAIT_POWER_LOST|WAIT_POWER|WAIT_SUPPLIES_CHANGED;
        }
        // A receive overflow may have lost transitions or directory changes.
        result=WAIT_POWER|WAIT_SUPPLIES_CHANGED;
    }
    if(ready&POLLIN){
        char message[8192];
        // Drain a burst as one event without starving timer and stop signals.
        for(int i=0;i<32;i++){
            ssize_t length=recv(events,message,sizeof(message),0);
            if(length>0)result|=power_event(message,(size_t)length);
            else if(length<0&&errno==ENOBUFS)result|=WAIT_POWER|WAIT_SUPPLIES_CHANGED;
            else break;
        }
    }
    return result;
}

static int module_changes(short ready) {
    if(ready&(POLLERR|POLLHUP|POLLNVAL)){
        disable_fd(&module_events);
        return WAIT_MODULE_LOST;
    }
    if(!(ready&POLLIN))return 0;
    int result=0;
    char buffer[4096] __attribute__((aligned(__alignof__(struct inotify_event))));
    ssize_t length=read(module_events,buffer,sizeof(buffer));
    for(ssize_t offset=0;offset+(ssize_t)sizeof(struct inotify_event)<=length;){
        const struct inotify_event *change=(const struct inotify_event *)(buffer+offset);
        if(change->mask&(IN_IGNORED|IN_DELETE_SELF|IN_MOVE_SELF)){
            disable_fd(&module_events);
            return result|WAIT_MODULE_LOST;
        }
        if(change->mask&IN_Q_OVERFLOW)result|=WAIT_MODULE;
        if(change->len&&!strcmp(change->name,"screen.event"))result|=WAIT_MODULE;
        offset+=(ssize_t)sizeof(*change)+change->len;
    }
    return result;
}

static int consume_counter(int *fd,short ready,int event,int lost) {
    if(ready&(POLLERR|POLLHUP|POLLNVAL)){
        disable_fd(fd);
        return lost;
    }
    if(ready&POLLIN){uint64_t count; if(read(*fd,&count,sizeof(count))==sizeof(count))return event;}
    return 0;
}

// Keep the armed alarm, power events and stop signal usable if poll fails.
// Never pass a large descriptor to FD_SET. Java backs off if both waits fail.
static int select_events(struct pollfd *fds,size_t count,int timeout_ms) {
    int highest=-1;
    fd_set reads;
    FD_ZERO(&reads);
    for(size_t i=0;i<count;i++){
        int fd=fds[i].fd;
        fds[i].revents=0;
        if(fd<0)continue;
        if(fd>=FD_SETSIZE){errno=EINVAL;return -1;}
        FD_SET(fd,&reads);
        if(fd>highest)highest=fd;
    }
    if(highest<0&&timeout_ms<0){errno=EBADF;return -1;}
    struct timeval timeout={.tv_sec=timeout_ms/1000,.tv_usec=(timeout_ms%1000)*1000};
    int n=select(highest+1,&reads,NULL,NULL,timeout_ms<0?NULL:&timeout);
    if(n>0)for(size_t i=0;i<count;i++)
        if(fds[i].fd>=0&&FD_ISSET(fds[i].fd,&reads))fds[i].revents=POLLIN;
    return n;
}

JNIEXPORT jint JNICALL Java_cn_astriafr_acobattery_daemon_Main_waitEvent(JNIEnv *env,jclass cls,jlong due,jlong wake_due,jlong quiet_at,jlong discharge_due,jboolean watch_power,jboolean skip_poll) {
    (void)env;(void)cls;
    // Filter before arming, even when the screen has only just turned off.
    // Neither timer may continue background polling after the cutoff.
    if(quiet_at!=INT64_MAX&&(wake_due>=quiet_at||remaining_timeout(quiet_at)==0)){
        if(due>=quiet_at||remaining_timeout(quiet_at)==0)due=discharge_due;
        wake_due=discharge_due;
    }
    int result=arm_timer(&alarm_fd,wake_due,WAIT_ALARM_LOST);
    int64_t normal_due=due<wake_due?due:alarm_fd>=0?INT64_MAX:wake_due;
    result|=arm_timer(&timer,normal_due,WAIT_TIMER_LOST);
    if(result)return result;
    struct pollfd fds[]={{timer,POLLIN,0},{alarm_fd,POLLIN,0},{watch_power?events:-1,POLLIN,0},{notify,POLLIN,0},{module_events,POLLIN,0}};
    int fallback=skip_poll,failed=0;
    const size_t count=sizeof(fds)/sizeof(fds[0]);
    for(;;){
        int timeout=timer>=0?-1:remaining_timeout(normal_due);
        int n=fallback?select_events(fds,count,timeout):poll(fds,count,timeout);
        if(n<0){
            if(errno==EINTR)continue;
            if(fallback){
                arm_timer(&alarm_fd,INT64_MAX,WAIT_ALARM_LOST);
                return -1;
            }
            fallback=1;
            failed=WAIT_POLL_FAILED;
            continue;
        }
        if(n==0){
            int sample=normal_due==discharge_due&&discharge_due!=INT64_MAX&&remaining_timeout(discharge_due)==0;
            return WAIT_TIMER|failed|(sample?WAIT_DISCHARGE:0);
        }
        int alarm_result=consume_counter(&alarm_fd,fds[1].revents,WAIT_TIMER,WAIT_ALARM_LOST);
        int timer_result=consume_counter(&timer,fds[0].revents,WAIT_TIMER,WAIT_TIMER_LOST);
        result=timer_result|alarm_result;
        result|=power_events(fds[2].revents);
        if(fds[3].revents){
            pthread_mutex_lock(&notify_lock);
            result|=consume_counter(&notify,fds[3].revents,WAIT_SIGNAL,WAIT_SIGNAL_LOST);
            pthread_mutex_unlock(&notify_lock);
        }
        result|=module_changes(fds[4].revents);
        // Consume repeated offline notifications locally. Do not trigger a Java
        // supply probe, reset the alarm or lose concurrent timer/signal events.
        if(result==WAIT_POWER&&quiet_at!=INT64_MAX&&remaining_timeout(quiet_at)==0)continue;
        if(result){
            // Require actual expiry, including the non-waking timer fallback.
            if(discharge_due!=INT64_MAX&&(((alarm_result&WAIT_TIMER)&&wake_due==discharge_due)||
                ((timer_result&WAIT_TIMER)&&normal_due==discharge_due)))
                result|=WAIT_DISCHARGE;
            return result|failed;
        }
    }
}
