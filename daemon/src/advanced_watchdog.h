#pragma once
#ifdef __ANDROID__
#include <sys/syscall.h>
#endif
#define ADV_NAME "charging-advanced.lease"
#define ADV_FILE DATA "/" ADV_NAME
#define ADV_HOLD DATA "/charging-advanced.unresolved"
// AdvancedIsolation.java. The old single-pulse values 1 and 2 retain their meaning.
enum { ADV_PULSE_MMI=1, ADV_VOOC_OFF=2, ADV_UFCS_OFF=4, ADV_PPS_OFF=8 };
#ifndef ADV_MODULE
#define ADV_MODULE "/sys/module/acol_charge"
#endif
#define ADV_CTL ADV_MODULE "/parameters/control"
#define ADV_OWNER ADV_MODULE "/parameters/owner"
#ifndef ADV_MMI
#define ADV_MMI "/sys/class/oplus_chg/battery/mmi_charging_enable"
#endif

struct advanced_lease {
    char token[33];
    long long deadline;
    int phase,pulse;
};

static int advanced_load(const char *boot,struct advanced_lease *s) {
    FILE *f=fopen(ADV_FILE,"r");
    if(!f)return errno==ENOENT?0:-1;
    char saved[37],extra;
    int n=fscanf(f,"%36s %32[0-9a-f] %lld %d %d %c",saved,s->token,&s->deadline,&s->phase,&s->pulse,&extra);
    int ok=!ferror(f)&&n==5&&strlen(saved)==36&&strlen(s->token)==32&&s->deadline>0&&
        s->phase>=0&&s->phase<=2&&s->pulse>=0&&s->pulse<=14&&
        (!s->pulse||s->phase==1)&&
        (!(s->pulse&ADV_PULSE_MMI)||!(s->pulse&(ADV_UFCS_OFF|ADV_PPS_OFF)));
    fclose(f);
    return !ok?-1:strcmp(saved,boot)?2:1;
}

static int advanced_owner(const char *token) {
    char owner[34];
    FILE *f=fopen(ADV_OWNER,"r");
    if(!f)return 0;
    int ok=fscanf(f,"%33s",owner)==1&&!strcmp(owner,token);
    fclose(f);
    return ok;
}

static int advanced_release_pulse(int pulse) {
    // Return only the outstanding bits. A retry must not release a subsequent manual vote.
    int pending=pulse;
    if(pulse&ADV_PULSE_MMI){
        int mmi=read_number(ADV_MMI);
        if(mmi==1||(mmi==0&&write_fv(ADV_MMI,1)&&read_number(ADV_MMI)==1))pending&=~ADV_PULSE_MMI;
    }
    if((pulse&ADV_VOOC_OFF)&&release_vote("VOOC_DISABLE",1,1,NULL))pending&=~ADV_VOOC_OFF;
    if((pulse&ADV_PPS_OFF)&&release_vote("PPS_DISABLE",1,1,NULL))pending&=~ADV_PPS_OFF;
    if((pulse&ADV_UFCS_OFF)&&release_vote("UFCS_DISABLE",1,1,NULL))pending&=~ADV_UFCS_OFF;
    return pending;
}

static int advanced_update(const char *boot,const struct advanced_lease *s,int phase,int pulse) {
    FILE *journal=fopen(ADV_FILE ".recover","w");
    if(!journal)return 0;
    int sent=fprintf(journal,"%s %s %lld %d %d\n",boot,s->token,s->deadline,phase,pulse);
    return !fclose(journal)&&sent>0&&rename(ADV_FILE ".recover",ADV_FILE)==0;
}

// Keep a failed field verification separate from the live lease. A retired
// module has no callbacks left to retry and cannot repair its historical count.
static int advanced_hold(const char *boot,const char *token,int skipped) {
    FILE *f=fopen(ADV_HOLD ".new","w");
    if(!f)return 0;
    int sent=fprintf(f,"%s %s %d\n",boot,token,skipped);
    return !fclose(f)&&sent>0&&rename(ADV_HOLD ".new",ADV_HOLD)==0;
}

static int advanced_check_hold(const char *boot) {
    FILE *f=fopen(ADV_HOLD,"r");
    if(!f)return errno==ENOENT;
    char saved[37],token[33],extra;
    int skipped;
    int ok=fscanf(f,"%36s %32[0-9a-f] %d %c",saved,token,&skipped,&extra)==3&&
        !ferror(f)&&strlen(saved)==36&&strlen(token)==32&&skipped>0;
    fclose(f);
    return ok&&(!strcmp(saved,boot)||unlink(ADV_HOLD)==0||errno==ENOENT);
}

// Phase 0 precedes loading, 1 precedes registration, 2 confirms retirement and pulse release.
// Never infer successful restoration from an unexpectedly absent module.
static int recover_advanced(const char *boot) {
    struct advanced_lease s;
    int live=advanced_load(boot,&s);
    if(!live)return advanced_check_hold(boot);
    if(live==2)return unlink(ADV_FILE)==0&&advanced_check_hold(boot);
    if(live<0)return 0;
    int pending=advanced_release_pulse(s.pulse);
    int pulse_ok=pending==0;
    if(pending!=s.pulse&&!advanced_update(boot,&s,s.phase,pending))pulse_ok=0;
    if(access(ADV_MODULE,F_OK)!=0)
        return errno==ENOENT&&s.phase!=1&&pulse_ok&&unlink(ADV_FILE)==0;
    if(!advanced_owner(s.token)){
        // Loading may have lost a race. No probe or pulse can be armed before phase 1.
        char other[34];
        FILE *owner=fopen(ADV_OWNER,"r");
        if(!owner)return 0;
        int foreign=fscanf(owner,"%33s",other)==1&&strlen(other)==32&&strcmp(other,s.token);
        fclose(owner);
        return s.phase==0&&!s.pulse&&foreign&&unlink(ADV_FILE)==0;
    }
    int fd=open(ADV_CTL,O_WRONLY|O_CLOEXEC);
    if(fd<0)return 0;
    int ok=write(fd,"0",1)==1;
    close(fd);
    if(!ok||!pulse_ok)return 0;
    FILE *f=fopen(ADV_CTL,"r");
    if(!f)return 0;
    int v[13];
    for(int i=0;i<13;i++)if(fscanf(f,"%d",&v[i])!=1){fclose(f);return 0;}
    char extra;
    int exact=fscanf(f," %c",&extra)==EOF&&!ferror(f);
    fclose(f);
    if(!exact||v[0]!=1||v[1]||v[2]||v[3]||v[4]||v[6]||v[7]||v[8]||v[9]||
       v[10]<0||v[11]<0||v[12]!=1)return 0;
    if(!advanced_owner(s.token))return 0;
    if(v[11]&&!advanced_hold(boot,s.token,v[11]))return 0;
    if(s.phase!=2&&!advanced_update(boot,&s,2,0))return 0;
#ifdef __ANDROID__
    if(!advanced_owner(s.token))return 0;
    if(syscall(__NR_delete_module,"acol_charge",O_NONBLOCK)!=0)return 0;
#endif
    return access(ADV_MODULE,F_OK)!=0&&errno==ENOENT&&unlink(ADV_FILE)==0;
}
