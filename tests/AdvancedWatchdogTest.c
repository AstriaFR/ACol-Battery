// Host-only recovery test. All paths refer to test fixtures, never to phone sysfs.
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <unistd.h>
#include <string.h>
#ifdef _WIN32
#include <windows.h>
// The Windows CRT cannot replace an existing destination with rename(3).
static int replace_fixture(const char *from,const char *to){
    return MoveFileExA(from,to,MOVEFILE_REPLACE_EXISTING)?0:-1;
}
#define rename replace_fixture
#endif

#ifndef O_CLOEXEC
#define O_CLOEXEC 0
#endif
#define DATA "."
#define ADV_MODULE "mock-module"
#define ADV_MMI "mock-mmi"
static int mmi,vooc,ufcs,pps,fail_pps,present,removed,stops;
static const char *boot="12345678-1234-1234-1234-123456789012";
static const char *token="0123456789abcdef0123456789abcdef";
static int release_vote(const char *name,int x,int y,void *unused){
    assert(x==1&&y==1&&!unused);
    if(!strcmp(name,"VOOC_DISABLE"))vooc=0;
    else if(!strcmp(name,"UFCS_DISABLE"))ufcs=0;
    else if(!strcmp(name,"PPS_DISABLE")){
        if(fail_pps)return 0;
        pps=0;
    }else assert(0);
    return 1;
}
static int read_number(const char *path){assert(!strcmp(path,ADV_MMI));return mmi;}
static int write_fv(const char *path,int value){assert(!strcmp(path,ADV_MMI));mmi=value;return 1;}
static int mock_access(const char *name,int how){
    assert(how==F_OK&&!strcmp(name,ADV_MODULE));
    if(present)return 0;
    errno=ENOENT;return -1;
}
static int mock_unlink(const char *path){
    if(!strcmp(path,"./charging-advanced.unresolved"))return remove(path);
    assert(!strcmp(path,"./charging-advanced.lease"));
    removed++;return 0;
}
static int mock_write(int fd,const char *s,int n){
    assert(fd==44&&n==1&&*s=='0');stops++;return 1;
}
static FILE *mock_file(const char *name,const char *mode){
    if(!strcmp(name,"mock-module/parameters/owner"))name="mock-owner.txt";
    if(!strcmp(name,"mock-module/parameters/control"))name="mock-control.txt";
    return fopen(name,mode);
}
#define access mock_access
#define unlink mock_unlink
#define fopen mock_file
#define open(path,flags) 44
#define write mock_write
#define close(fd) ((void)(fd))
#include "../daemon/src/advanced_watchdog.h"

static void fixture(const char *path,const char *s){
    FILE *f=fopen(path,"w");assert(f);fputs(s,f);fclose(f);
}
static void prepare(int phase,int pulse){
    char text[128];
    snprintf(text,sizeof(text),"%s %s 4000 %d %d\n",boot,token,phase,pulse);
    fixture(ADV_FILE,text);
}
int main(void){
    struct advanced_lease s;
    fixture(ADV_FILE,"bad");
    assert(advanced_load(boot,&s)<0&&!recover_advanced(boot));
    prepare(0,0);
    assert(advanced_load(boot,&s)==1&&s.deadline==4000&&!strcmp(s.token,token));
    assert(recover_advanced(boot)&&removed==1);
    prepare(1,1);
    assert(!recover_advanced(boot)&&mmi==1&&removed==1);
    vooc=1;prepare(1,2);
    assert(!recover_advanced(boot)&&vooc==0&&removed==1);
    prepare(2,0);
    assert(recover_advanced(boot)&&removed==2);
    present=1;
    fixture(ADV_OWNER,"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
    prepare(0,0);
    assert(recover_advanced(boot)&&removed==3&&!stops);
    prepare(1,0);
    assert(!recover_advanced(boot)&&removed==3&&!stops);
    fixture(ADV_OWNER,token);
    fixture(ADV_CTL,"1 0 0 1 0 4540 0 0 0 0 2 1 1");
    assert(!recover_advanced(boot)&&removed==3&&stops==1);
    assert(!fopen(ADV_HOLD,"r"));
    fixture(ADV_CTL,"1 0 0 0 0 4540 0 0 0 0 2 1 1");
    assert(!recover_advanced(boot)&&removed==3&&stops==2);
    assert(advanced_load(boot,&s)==1&&s.phase==2&&!s.pulse&&advanced_check_hold(boot));
    FILE *held=fopen(ADV_HOLD,"r");assert(held);fclose(held);
    present=0;
    assert(recover_advanced(boot)&&removed==4&&advanced_check_hold(boot));
    assert(advanced_check_hold("new-boot")&&!fopen(ADV_HOLD,"r"));
    present=1;
    fixture(ADV_CTL,"1 0 0 0 0 4540 0 0 0 0 2 0 1");
    prepare(2,0);
    assert(!recover_advanced(boot)&&removed==4&&stops==3);
    assert(recover_advanced("old-boot")&&removed==5&&stops==3);
    for(int mask=0;mask<=16;mask++){
        prepare(1,mask);
        int valid=mask<=3||(mask<=14&&!(mask&1));
        assert(advanced_load(boot,&s)==(valid?1:-1));
        if(!valid)continue;
        mmi=0;vooc=ufcs=pps=1;
        assert(advanced_release_pulse(s.pulse)==0);
        assert(mmi==!!(mask&1)&&vooc==!(mask&2)&&ufcs==!(mask&4)&&pps==!(mask&8));
    }
    prepare(2,4);assert(advanced_load(boot,&s)==-1);
    prepare(0,2);assert(advanced_load(boot,&s)==-1);
    prepare(1,14);vooc=ufcs=pps=fail_pps=1;
    assert(!recover_advanced(boot)&&!vooc&&!ufcs&&pps);
    assert(advanced_load(boot,&s)==1&&s.pulse==8);
    fail_pps=0;vooc=ufcs=1;
    assert(!recover_advanced(boot)&&!pps&&vooc&&ufcs);
    assert(advanced_load(boot,&s)==1&&s.phase==2&&s.pulse==0);
    puts("Advanced watchdog recovery checks passed");
    return 0;
}
