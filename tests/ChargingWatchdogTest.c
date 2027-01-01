// Run as an unprivileged user in a writable temporary directory. All votes are fixtures.
#define _GNU_SOURCE
#include <unistd.h>
#include <assert.h>
#include <stdio.h>
#include <string.h>
#define DATA "."
#define WATCHDOG_LOCK "./lock"
#define VOTES "./mock-votes"
#define THERMAL_ROOT "./mock-thermal"
static int recorder(void);
static int reads;
static FILE *count_reads(const char *path,const char *mode) {
    if(!strcmp(path,"./charging-force.lease")&&!strcmp(mode,"r"))reads++;
    return fopen(path,mode);
}
#define fopen count_reads
#define execl(...) recorder()
#include "../daemon/src/charging_watchdog.h"
#undef execl
#undef fopen

static const char *mode;

static void publish(const char *entry,long long deadline) {
    char boot[37];
    assert(boot_id(boot));
    FILE *out=fopen("next","w");
    assert(out&&fprintf(out,"%s %lld 0 %s\n",boot,deadline,entry)>0);
    assert(fclose(out)==0&&rename("next",LEASE)==0);
}

static int recorder(void) {
    assert(getenv("ACO_CHARGING_WATCHDOG"));
    if(!strcmp(mode,"quick")){
        char boot[37];
        assert(boot_id(boot));
        FILE *file=fopen(SHELL_MARKER,"w");
        assert(file&&fprintf(file,"%s 7\n",boot)>0&&fclose(file)==0);
        _exit(42);
    }
    if(!strcmp(mode,"idle")){
        for(int i=0;i<12;i++){
            assert(close(creat("unrelated",0600))==0&&unlink("unrelated")==0);
            usleep(300000);
        }
        _exit(42);
    }
    publish("- 0 0",1); // Non-current records must not expire.
    usleep(150000);
    if(!strcmp(mode,"exit"))_exit(42);
    if(!strcmp(mode,"lost")){
        assert(rename("../data","../moved")==0);
        usleep(100000);
    }
    publish("PPS_CURR 1200 0",elapsed_ms()+250);
    if(!strcmp(mode,"release")){
        assert(unlink(LEASE)==0);
        usleep(1300000);
        _exit(42);
    }
    sleep(5);
    _exit(43); // A missed publication or failed polling fallback.
}

int main(int argc,char **argv) {
    assert(argc==2&&getuid()!=0);
    mode=argv[1];
    char work[]="test-XXXXXX";
    assert(mkdtemp(work)&&chdir(work)==0&&mkdir("data",0700)==0&&chdir("data")==0);
    assert(mkdir(VOTES,0700)==0&&mkdir(VOTES "/PPS_CURR",0700)==0);
    const char *active=VOTES "/PPS_CURR/force_active",*value=VOTES "/PPS_CURR/force_val";
    assert(close(creat(active,0600))==0&&close(creat(value,0600))==0);
    assert(write_fv(active,1)&&write_fv(value,1200));
    const char *zone=THERMAL_ROOT "/thermal_zone7",*type=THERMAL_ROOT "/thermal_zone7/type";
    const char *emul=THERMAL_ROOT "/thermal_zone7/emul_temp";
    assert(mkdir(THERMAL_ROOT,0700)==0&&mkdir(zone,0700)==0);
    FILE *file=fopen(type,"w");
    assert(file&&fputs("shell_back",file)>=0&&fclose(file)==0);
    assert(close(creat(emul,0600))==0&&write_fv(emul,1));
    alarm(7);
    long long start=elapsed_ms();
    int result=supervise_recorder();
    long long duration=elapsed_ms()-start;
    int expired=!strcmp(mode,"lost")||!strcmp(mode,"expire");
    printf("%s result=%d duration=%lld ms reads=%d\n",mode,result,duration,reads);
    if(!strcmp(mode,"idle"))assert(reads==4); // Initial recovery, pre/post watch, exit recovery.
    assert(result==(expired?75:42));
    assert(read_number(active)==!expired&&access(LEASE,F_OK)<0&&errno==ENOENT);
    assert(read_number(emul)==(strcmp(mode,"quick")!=0));
    assert(unlink(emul)==0&&unlink(type)==0&&rmdir(zone)==0&&rmdir(THERMAL_ROOT)==0);
    assert(unlink(active)==0&&unlink(value)==0&&rmdir(VOTES "/PPS_CURR")==0&&rmdir(VOTES)==0);
    assert(unlink(WATCHDOG_LOCK)==0&&chdir("..")==0);
    assert(rmdir(!strcmp(mode,"lost")?"moved":"data")==0&&chdir("..")==0&&rmdir(work)==0);
    return 0;
}
