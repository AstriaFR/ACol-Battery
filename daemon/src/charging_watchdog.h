#pragma once
#include <sys/types.h>
#include <sys/stat.h>
#include <sys/file.h>
#include <sys/inotify.h>
#include <poll.h>
#include <sys/prctl.h>
#include <sys/wait.h>
#include <unistd.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#define LEASE_NAME "charging-force.lease"
#define LEASE DATA "/" LEASE_NAME
#ifndef VOTES
#define VOTES "/proc/oplus-votable"
#endif

struct lease {
    long long deadline;
    char node[16];
    int cooldown,previous,pending;
    int fv_active,fv_saved,fv_applied,fv_pending;
};

static int boot_id(char id[37]) {
    FILE *file=fopen("/proc/sys/kernel/random/boot_id","r");
    if(!file)return 0;
    int valid=fscanf(file,"%36s",id)==1&&strlen(id)==36;
    fclose(file);
    return valid;
}

// One shared startup budget under the supervisor lock, before the recorder exists.
// Exit recovery and live deadline checks never wait for these retries.
static int retry_startup(int *attempt) {
    static const long delays_ms[]={100,300,600};
    if(!attempt||*attempt>=3)return 0;
    struct timespec delay={0,delays_ms[(*attempt)++]*1000000L};
    while(nanosleep(&delay,&delay)<0&&errno==EINTR){}
    return 1;
}

// 0 absent, 1 same boot, 2 previous boot, -1 invalid, -2 read failure.
static int load_lease(const char *boot,struct lease *state) {
    FILE *file=fopen(LEASE,"r");
    if(!file)return errno==ENOENT?0:-2;
    char saved[37],extra;
    memset(state,0,sizeof(*state));
    int fields=fscanf(file,"%36s %lld %d %15s %d %d %d %d %d %d",
        saved,&state->deadline,&state->cooldown,state->node,&state->previous,&state->pending,
        &state->fv_active,&state->fv_saved,&state->fv_applied,&state->fv_pending);
    int trailing=fscanf(file," %c",&extra)==1;
    int failed=ferror(file);
    fclose(file);
    if(failed)return -2;
    if(trailing||(fields!=6&&fields!=10)||strlen(saved)!=36)return -1;
    if(strcmp(saved,boot))return 2;
    if(fields==10&&(state->fv_active<0||state->fv_active>1||
        state->fv_saved<(state->fv_active?3500:0)||state->fv_saved>4800||
        (state->fv_applied&&(state->fv_applied<3500||state->fv_applied>4800))||
        (state->fv_pending&&(state->fv_pending<3500||state->fv_pending>4800))||
        (!state->fv_applied&&!state->fv_pending)))return -1;
    if(state->deadline<=0||state->cooldown<0||state->cooldown>1||
        state->previous<0||state->previous>15000||state->pending<0||state->pending>15000)return -1;
    if(!strcmp(state->node,"-"))return state->previous==0&&state->pending==0?1:-1;
    if(strcmp(state->node,"UFCS_CURR")&&strcmp(state->node,"PPS_CURR")&&strcmp(state->node,"VOOC_CURR"))return -1;
    return state->previous+state->pending>0?1:-1;
}

static int read_number(const char *path) {
    FILE *file=fopen(path,"r");
    if(!file)return -1;
    int value;
    int valid=fscanf(file,"%d",&value)==1&&value>=0;
    fclose(file);
    return valid?value:-1;
}

static int release_vote(const char *node,int previous,int pending,int *attempt) {
    char active[80],value[80];
    snprintf(active,sizeof(active),VOTES "/%s/force_active",node);
    snprintf(value,sizeof(value),VOTES "/%s/force_val",node);
    for(;;){
        int enabled=read_number(active);
        if(enabled==0)return 1;
        int current=enabled==1?read_number(value):-1;
        if(current>=0){
            if(current!=previous&&current!=pending)return 1;
            break;
        }
        if(!retry_startup(attempt))return 0;
    }
    int fd=open(active,O_WRONLY|O_CLOEXEC);
    if(fd<0)return 0;
    int written=write(fd,"0",1)==1;
    close(fd);
    return written&&read_number(active)==0;
}

static int write_fv(const char *path,int value) {
    char text[16];
    int length=snprintf(text,sizeof(text),"%d",value);
    int fd=open(path,O_WRONLY|O_CLOEXEC);
    if(fd<0)return 0;
    int ok=write(fd,text,(size_t)length)==length;
    close(fd);
    return ok&&read_number(path)==value;
}

static int restore_fv(const struct lease *state,int *attempt) {
    if(!state->fv_applied&&!state->fv_pending)return 1;
    const char *active=VOTES "/FV_MAX/force_active",*value=VOTES "/FV_MAX/force_val";
    int enabled,current;
    for(;;){
        enabled=read_number(active);
        current=read_number(value);
        if(enabled>=0&&enabled<=1&&current>=0)break;
        if(!retry_startup(attempt))return 0;
    }
    if(current==state->fv_saved&&enabled==state->fv_active)return 1;
    // Match ChargingFloatVoltage: only a confirmed handoff may restore a prior
    // active manual value from a completely cleared vote.
    int cleared=state->fv_active&&state->fv_applied&&!enabled&&!current&&
        (!state->fv_pending||state->fv_pending==state->fv_saved);
    if(!cleared&&(!current||(current!=state->fv_applied&&current!=state->fv_pending)))return 1;
    if(read_number(active)!=enabled||read_number(value)!=current)return 0;
    if(enabled&&!state->fv_active&&!write_fv(active,0))return 0;
    if(current!=state->fv_saved&&!write_fv(value,state->fv_saved))return 0;
    return !state->fv_active||(read_number(value)==state->fv_saved&&read_number(active)==enabled&&write_fv(active,1));
}

// A separate marker also covers shell simulation when acceleration is off.
// Never accept a path from the marker or reset a zone that changed identity.
#include "advanced_watchdog.h"
#define SHELL_MARKER DATA "/shell-temperature.lease"
#ifndef THERMAL_ROOT
#define THERMAL_ROOT "/sys/class/thermal"
#endif
static int recover_shell_temperature(const char *boot) {
    FILE *file=fopen(SHELL_MARKER,"r");
    if(!file)return errno==ENOENT;
    char saved[37],extra,type[32],path[128];
    unsigned zone;
    int valid=fscanf(file,"%36s %6u %c",saved,&zone,&extra)==2&&strlen(saved)==36&&!ferror(file);
    fclose(file);
    if(!valid)return 0;
    if(!strcmp(saved,boot)){
        snprintf(path,sizeof(path),THERMAL_ROOT "/thermal_zone%u/type",zone);
        file=fopen(path,"r");
        if(!file)return 0;
        int matches=fscanf(file,"%31s",type)==1&&!strcmp(type,"shell_back");
        fclose(file);
        if(!matches)return 0;
        snprintf(path,sizeof(path),THERMAL_ROOT "/thermal_zone%u/emul_temp",zone);
        int fd=open(path,O_WRONLY|O_CLOEXEC);
        if(fd<0)return 0;
        int written=write(fd,"0",1)==1;
        close(fd);
        if(!written)return 0;
    }
    return unlink(SHELL_MARKER)==0||errno==ENOENT;
}

// Retry reads only. Never replay an earlier driver write after an uncertain result.
static const char *recover_lease_issue(const char *boot,int *attempt) {
    struct lease state;
    int loaded;
    do{loaded=load_lease(boot,&state);}while(loaded==-2&&retry_startup(attempt));
    if(loaded==0)return NULL;
    if(loaded==-2)return "无法读取 charging-force.lease";
    if(loaded<0)return "charging-force.lease 格式或取值无效";
    if(loaded==1){
        int current=!strcmp(state.node,"-")||release_vote(state.node,
            state.previous?state.previous:state.pending,state.pending?state.pending:state.previous,attempt);
        int cooldown=!state.cooldown||release_vote("COOL_DOWN",0,0,attempt);
        int fv=restore_fv(&state,attempt);
        if(!current)return "无法解除协议电流覆盖";
        if(!cooldown)return "无法解除 COOL_DOWN 覆盖";
        if(!fv)return "无法恢复 FV_MAX 覆盖";
    }
    if(unlink(LEASE)==0||errno==ENOENT)return NULL;
    return "无法删除已处理的 charging-force.lease";
}

static int recover_lease(const char *boot) {
    return recover_lease_issue(boot,NULL)==NULL;
}

static long long elapsed_ms(void) {
    struct timespec now;
    if(clock_gettime(CLOCK_BOOTTIME,&now))return -1;
    return (long long)now.tv_sec*1000+now.tv_nsec/1000000;
}

static volatile sig_atomic_t child_event;

static void on_sigchld(int sig) {
    (void)sig;
    child_event=1;
}

// Owner replaces the lease by rename, so watch its directory, not the old inode.
static int watch_lease(void) {
    int fd=inotify_init1(IN_NONBLOCK|IN_CLOEXEC);
    if(fd<0)return -1;
    if(inotify_add_watch(fd,DATA,IN_MOVED_TO|IN_MOVED_FROM|IN_DELETE|IN_CLOSE_WRITE|
            IN_DELETE_SELF|IN_MOVE_SELF|IN_ONLYDIR)<0){
        close(fd);
        return -1;
    }
    return fd;
}

// Unblock SIGCHLD atomically with the wait, including an exit after waitpid.
// Return to waitpid on any interruption. Lost watches fall back to polling.
static int wait_lease_change(int fd,const sigset_t *mask) {
    struct pollfd item={fd,POLLIN,0};
    char buffer[4096] __attribute__((aligned(__alignof__(struct inotify_event))));
    for(;;){
        int ready=ppoll(&item,1,NULL,mask);
        if(child_event)return 0;
        if(ready<0)return errno==EINTR?0:-1;
        if(item.revents&(POLLERR|POLLHUP|POLLNVAL))return -1;
        ssize_t count=read(fd,buffer,sizeof(buffer));
        if(count<=0)return count<0&&errno==EINTR?0:-1;
        int changed=0;
        for(ssize_t pos=0;pos<count;){
            const struct inotify_event *event=(const struct inotify_event *)(buffer+pos);
            if(event->mask&(IN_IGNORED|IN_UNMOUNT|IN_DELETE_SELF|IN_MOVE_SELF|IN_Q_OVERFLOW))return -1;
            if(event->len&&(!strcmp(event->name,LEASE_NAME)||!strcmp(event->name,ADV_NAME)))changed=1;
            pos+=sizeof(*event)+event->len;
        }
        if(changed)return 0;
    }
}

static int acquire_supervisor_lock(int max_wait_ms) {
    int lock=open(WATCHDOG_LOCK,O_CREAT|O_RDWR|O_CLOEXEC,0600);
    if(lock<0)return -1;
    int waited=0;
    for(;;){
        if(flock(lock,LOCK_EX|LOCK_NB)==0)return lock;
        if(errno==EINTR)continue;
        if(errno!=EWOULDBLOCK){close(lock);return -1;}
        if(waited>=max_wait_ms){close(lock);return -2;}
        struct timespec step={0,50000000L};
        nanosleep(&step,NULL);
        waited+=50;
    }
}

static int supervise_recorder(void) {
    int lock=acquire_supervisor_lock(2000);
    if(lock==-2)return 73;
    if(lock<0)return 1;
    char boot[37];
    int attempt=0,has_boot;
    do{has_boot=boot_id(boot);}while(!has_boot&&retry_startup(&attempt));
    const char *issue="原生监护无法读取有效的 boot_id";
    if(has_boot){
        long long now;
        do{now=elapsed_ms();}while(now<0&&retry_startup(&attempt));
        issue=now<0?"原生监护无法读取 CLOCK_BOOTTIME":recover_lease_issue(boot,&attempt);
        if(!recover_shell_temperature(boot)&&!issue)issue="无法解除壳温模拟";
    }
    int advanced_ready=has_boot&&recover_advanced(boot);
    if(!advanced_ready&&!issue)issue="进阶接管尚未恢复";
    int watch=issue==NULL;
    struct sigaction sa;
    memset(&sa,0,sizeof(sa));
    sa.sa_handler=on_sigchld;
    sigemptyset(&sa.sa_mask);
    int can_wait=sigaction(SIGCHLD,&sa,NULL)==0;
    sigset_t chld,oldmask;
    sigemptyset(&chld);
    sigaddset(&chld,SIGCHLD);
    if(sigprocmask(SIG_BLOCK,&chld,&oldmask)<0)return 1;
    pid_t supervisor=getpid(),child=fork();
    if(child<0)return 1;
    if(child==0){
        struct sigaction dfl;
        memset(&dfl,0,sizeof(dfl));
        dfl.sa_handler=SIG_DFL;
        sigemptyset(&dfl.sa_mask);
        sigaction(SIGCHLD,&dfl,NULL);
        sigprocmask(SIG_SETMASK,&oldmask,NULL);
        if(prctl(PR_SET_PDEATHSIG,SIGKILL)<0||getppid()!=supervisor)_exit(1);
        unsetenv("ACO_ADVANCED_WATCHDOG");
        if(watch){
            if(advanced_ready&&setenv("ACO_ADVANCED_WATCHDOG","1",1)<0)_exit(1);
            if(setenv("ACO_CHARGING_WATCHDOG","1",1)<0)_exit(1);
            unsetenv("ACO_CHARGING_WATCHDOG_ERROR");
        }else{
            if(unsetenv("ACO_CHARGING_WATCHDOG")<0)_exit(1);
            setenv("ACO_CHARGING_WATCHDOG_ERROR",issue,1);
        }
        execl("/system/bin/app_process","app_process","/system/bin","cn.astriafr.acobattery.daemon.Main",RUNTIME,DATA,(char *)NULL);
        _exit(1);
    }
    int status,timed_out=0;
    pid_t ended;
    struct timespec wait_step={1,0};
    sigset_t idle_mask=oldmask;
    sigdelset(&idle_mask,SIGCHLD);
    int lease_fd=-1;
    for(;;){
        child_event=0;
        ended=waitpid(child,&status,watch?WNOHANG:0);
        if(ended<0){
            if(errno==EINTR)continue;
            return 1;
        }
        if(ended==child){
            if(WIFEXITED(status)||WIFSIGNALED(status))break;
            continue;
        }
        struct lease state;
        int live=load_lease(boot,&state);
        long long now=elapsed_ms();
        int active=live==1&&strcmp(state.node,"-")!=0;
        struct advanced_lease adv;
        int advanced=advanced_load(boot,&adv);
        if((live!=0&&live!=1)||(active&&(now<0||now>=state.deadline))||
            (advanced!=0&&(advanced!=1||now<0||now>=adv.deadline))){
            // Switch to a blocking wait so the recorder cannot write after recovery.
            kill(child,SIGKILL);
            timed_out=1;
            watch=0;
            continue;
        }
        // Cooldown and FV alone need exit recovery but have no deadline.
        if(!active&&!advanced&&can_wait){
            if(lease_fd<0){
                lease_fd=watch_lease();
                if(lease_fd>=0)continue; // Re-read after arming to close the rename race.
            }else if(wait_lease_change(lease_fd,&idle_mask)==0)continue;
            can_wait=0;
        }
        if(lease_fd>=0){close(lease_fd);lease_fd=-1;}
        sigtimedwait(&chld,NULL,&wait_step);
    }
    if(lease_fd>=0)close(lease_fd);
    // Revoke the forced current before restoring the PPS overcurrent threshold.
    if(has_boot){recover_lease(boot);recover_advanced(boot);recover_shell_temperature(boot);}
    if(timed_out)return 75;
    return WIFEXITED(status)?WEXITSTATUS(status):1;
}
