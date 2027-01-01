#define _GNU_SOURCE
#include <sys/types.h>
#include <sys/stat.h>
#include <unistd.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <sys/file.h>
#include <errno.h>

#define DATA "/data/adb/aco_battery_app"
#define RUNTIME DATA "/runtime"
#define WATCHDOG_LOCK DATA "/charging-force.lock"
#include "charging_watchdog.h"

static int wait_supervisor_stopped(void) {
    int lock=open(WATCHDOG_LOCK,O_RDWR|O_CLOEXEC);
    if(lock<0)return errno==ENOENT?0:1;
    while(flock(lock,LOCK_EX)<0){
        if(errno!=EINTR){close(lock);return 1;}
    }
    close(lock);
    return 0;
}

static void move_group(const char *path) {
    int fd=open(path,O_WRONLY|O_CLOEXEC);if(fd<0)return;
    char text[32];int n=snprintf(text,sizeof(text),"%ld",(long)getpid());
    if(write(fd,text,(size_t)n)<0){}close(fd);
}
int main(int argc,char **argv) {
    if(getuid()!=0||argc!=2)return 1;
    if(!strcmp(argv[1],"--supervise-recorder"))return supervise_recorder();
    if(!strcmp(argv[1],"--recover-advanced")){
        char boot[37];
        return boot_id(boot)&&recover_advanced(boot)?0:1;
    }
    if(!strcmp(argv[1],"--wait-stopped"))return wait_supervisor_stopped();
    if(strcmp(argv[1],RUNTIME "/service.sh")&&strcmp(argv[1],RUNTIME "/transfer.sh"))return 1;
    pid_t pid=fork();if(pid<0)return 1;if(pid>0)return 0;
    if(setsid()<0)_exit(1);
    pid=fork();if(pid<0)_exit(1);if(pid>0)_exit(0);
    chdir("/");umask(077);
    int input=open("/dev/null",O_RDONLY),output=open("/data/adb/aco_battery_app/supervisor.log",O_WRONLY|O_CREAT|O_APPEND,0600);
    if(input<0||output<0)_exit(1);
    struct stat log_stat;
    if(fstat(output,&log_stat)==0&&log_stat.st_size>262144){if(ftruncate(output,0)<0){}}
    dup2(input,0);dup2(output,1);dup2(output,2);if(input>2)close(input);if(output>2)close(output);
    // Detach from the UI's freezer/process cgroup as well as its session.
    move_group("/sys/fs/cgroup/cgroup.procs");move_group("/acct/cgroup.procs");
    execl("/system/bin/sh","sh",argv[1],(char *)NULL);_exit(1);
}
