// SPDX-License-Identifier: GPL-2.0-only
// Host ABI/state test. Supply an empty linux/ include tree with tests/advanced_kernel.py.
// Probes deliberately fail to resolve. No kernel memory or sysfs access.
#include <assert.h>
#include <stdint.h>
#include <stdbool.h>
#include <stdlib.h>
#include <stdio.h>
#include <string.h>
#include <errno.h>
typedef uint64_t u64;
typedef uint32_t u32;
typedef uint8_t u8;
typedef int32_t s32;
typedef int atomic_t;
typedef u32 kprobe_opcode_t;
struct kernel_param {int dummy;};
struct kernel_param_ops {
    int (*get)(char *, const struct kernel_param *);
    int (*set)(const char *, const struct kernel_param *);
};
struct pt_regs {u64 regs[31];};
struct kprobe {
    const char *symbol_name;
    unsigned offset;
    u32 *addr,opcode;
    int (*pre_handler)(struct kprobe *, struct pt_regs *);
};
struct work_struct {void (*func)(struct work_struct *);};
static int registrations,unregistered;
static u64 now;
static struct work_struct *current_work(void){return NULL;}
static int register_kprobe(struct kprobe *p){
    registrations++;
    assert(!p->symbol_name||!strncmp(p->symbol_name,"oplus_chg_v2:",13));
    return -ENOENT;
}
static void unregister_kprobe(struct kprobe *p){(void)p;unregistered++;}
static int kstrtoint(const char *text,int radix,int *out){
    char *end;
    *out=(int)strtol(text,&end,radix);
    return *end||end==text?-EINVAL:0;
}
#define PAGE_SIZE 4096
#define __init
#define __exit
#define __maybe_unused
#define DEFINE_MUTEX(x) int x
#define DECLARE_DELAYED_WORK(x,y) int x
#define HZ 100
#define NSEC_PER_SEC 1000000000ULL
#define ktime_get_boottime_ns() now
#define mutex_lock(x) ((void)(x))
#define mutex_unlock(x) ((void)(x))
#define schedule_delayed_work(x,y) ((void)(x))
#define cancel_delayed_work_sync(x) ((void)(x))
#define module_param_string(...)
#define module_param_cb(...)
#define MODULE_LICENSE(...)
#define MODULE_DESCRIPTION(...)
#define MODULE_INFO(...)
#define module_init(...)
#define module_exit(...)
#define pr_info(...) ((void)0)
#define pr_warn(...) ((void)0)
#define pr_err(...) ((void)0)
#define scnprintf snprintf
#define ARRAY_SIZE(a) (sizeof(a)/sizeof(a[0]))
#define ATOMIC_INIT(x) (x)
#define atomic_read(p) (*(p))
#define atomic_set(p,v) (*(p)=(v))
#define atomic_set_release(p,v) atomic_set(p,v)
#define atomic_add(n,p) (*(p)+=(n))
#define atomic_inc(p) (++*(p))
#define atomic_inc_return(p) (++*(p))
static int atomic_xchg(int *p,int n){int old=*p;*p=n;return old;}
static int atomic_cmpxchg_acquire(int *p,int old,int n){return *p==old?atomic_xchg(p,n):*p;}
#define local_irq_save(flags) ((flags)=0)
#define local_irq_restore(flags) ((void)(flags))
#define cpu_relax()
#define sysfs_streq(a,b) (!strcmp(a,b))
#define cmpxchg(p,a,b) __sync_val_compare_and_swap(p,a,b)
#define READ_ONCE(v) (v)
#define WRITE_ONCE(v,n) ((v)=(n))
#include "../kernel/acol_charge.c"

static s32 third=4400,neighbor=7000;

static void pps55_session(void){
    char buf[PAGE_SIZE];
    assert(!(capabilities()&EXTRA));
    assert(command("8 1 1 4540 0 0 0 6400",NULL));
    pps_ocp.ready=true; // Unique scanner result on a simulated PPS device.
    assert(capabilities()&EXTRA);
    assert(command("8 1 1 4540 0 0 0 6100",NULL));
    assert(command("8 0 0 4540 0 0 0 6400",NULL));
    assert(!command("8 1 1 4540 0 0 0 6400",NULL));
    assert(third==4400&&pps_ocp.target==6400);
    assert(command("8 1 1 4540 0 0 0 11400",NULL));
    pps_ibat_update_locked(&third,&neighbor,pps_ocp.target);
    assert(third==6400&&neighbor==7000);
    pps_ibat_update_locked(&third,&neighbor,pps_ocp.target);
    assert(pps_unlock_stat_get(buf,NULL)>0&&!strcmp(buf,"1 1 1 4400 6400 6400 0 1\n"));
    assert(!command("8 1 1 4540 0 0 0 0",NULL));
    assert(third==4400&&!pps_ocp.active&&!pps_ocp.third&&atomic_read(&acol_restored)==1);
    assert(!command("8 1 1 4540 0 0 0 6400",NULL));
    pps_ibat_update_locked(&third,&neighbor,pps_ocp.target);
    neighbor=7100;
    pps_ibat_update_locked(&third,&neighbor,pps_ocp.target);
    assert(pps_ocp.poisoned&&third==4400&&neighbor==7100&&!(capabilities()&EXTRA));
    assert(!command("8 1 1 4540 0 0 0 0",NULL));

    memset(&pps_ocp,0,sizeof(pps_ocp));
    pps_ocp.ready=true;third=8000;neighbor=13000;
    assert(!command("8 1 1 4540 0 0 0 11400",NULL));
    pps_ibat_update_locked(&third,&neighbor,pps_ocp.target);
    assert(third==11400&&neighbor==13000);
    assert(pps_ibat_eligible(3500,6400)&&pps_ibat_eligible(5000,6400));
    assert(!pps_ibat_eligible(3499,6400)&&!pps_ibat_eligible(5001,6400));
    assert(pps_ibat_eligible(6500,11400)&&pps_ibat_eligible(8500,11400));
    assert(!pps_ibat_eligible(6499,11400)&&!pps_ibat_eligible(8501,11400));
}

static void warm_restore_fields(void){
    u32 row=4540;
    assert(acol_release_word(&row,4540,4430)==ACOL_RESTORED&&row==4430);
    assert(acol_release_word(&row,4540,4430)==ACOL_RESTORED&&row==4430);
    row=4420;
    assert(acol_release_word(&row,4540,4430)==ACOL_REPLACED&&row==4420);
    // Host addresses must fit the kernel shim's unsigned long.
    if(sizeof(unsigned long)<sizeof(uintptr_t))return;
    s32 def=495,nh=495,hi=510;
    struct warm_slot slot={
        .def_addr=(unsigned long)&def,.nh_addr=(unsigned long)&nh,.hi_addr=(unsigned long)&hi,
        .orig_def=440,.orig_nh=430,.over_high=500,.target_temp=495,
        .captured=true,.active=true,.poisoned=true
    };
    assert(warm_restore_slot_locked(&slot)==ACOL_RESTORED&&def==440&&nh==430&&hi==510&&!slot.active);
    slot.active=true;def=495;nh=600;
    assert(warm_restore_slot_locked(&slot)==ACOL_REPLACED&&def==440&&nh==600&&!slot.active);
    slot.active=true;def=590;nh=495;
    assert(warm_restore_slot_locked(&slot)==ACOL_REPLACED&&def==590&&nh==430);
    slot.active=true;slot.poisoned=false;def=495;nh=485;hi=500;
    assert(warm_restore_slot_locked(&slot)==ACOL_RESTORED&&def==440&&nh==430);
}

int main(int argc,char **argv){
    char buf[PAGE_SIZE];
    assert(argc==2);
    warm_restore_fields();
    assert(command("8",NULL)!=0);
    assert(acol_init()!=0);
    strcpy(owner,"0123456789abcdef0123456789abcdef");
    assert(!acol_init()&&!registrations);
    assert(command("13",NULL)!=0);
    assert(command(!strcmp(argv[1],"8")?"8 55":argv[1],NULL)==0&&registrations>0);
    assert(capabilities()==0);
    assert(command("8 1 1 4540 1 0 0 0",NULL)!=0);
    assert(command("15",NULL)!=0);
    // Only simulate registration flags. Callback code cannot resolve a real address.
    vote_kp_ok=true;
    if(acol_proto==14){
        svooc_notify_kp_ok=svooc_curr_kp_ok=svooc_reset_kp_ok=true;
        g_sv_safe_s=1;g_sv_safe_e=2;g_sv_off_adapter_type=4;
        assert(command("14 1 1 4540 0 0 1500 0",NULL));
        assert(command("14 1 0 4540 0 0 1550 0",NULL));
        assert(command("14 0 0 4540 0 0 0 4000",NULL));
        svooc_txbuff_kp_ok=true;
        assert(command("14 1 0 4540 0 0 1500 4000",NULL));
        assert(!command("14 0 0 4540 0 0 0 4000",NULL));
        assert(!svooc_full_hook&&!svooc_ibus_ma&&svooc_init_cap_ma==4000);
        assert(!command("14 1 0 4540 0 0 1500 0",NULL));
        assert(svooc_ibus_ma==1500&&svooc_full_hook&&!full_hook);
        svooc_warm_kp_ok=svooc_vphy_warm_kp_ok=true;
        assert(capabilities()&WARM);
        for(int layers=0;layers<4;layers++){
            struct warm_slot *vooc=&warm_slots[WARM_SLOT_VOOC], *vphy=&warm_slots[WARM_SLOT_VPHY];
            vooc->active=vooc->captured=!!(layers&1);
            vphy->active=vphy->captured=!!(layers&2);
            assert(svooc_stat_get(buf,NULL)>0);
            char *cursor=buf;
            for(int i=1;i<=19;i++){
                char *end;
                long value=strtol(cursor,&end,10);
                assert(end!=cursor);
                if(i==9||i==10)assert(value==!!(layers&1));
                if(i==15||i==19)assert(value==!!(layers&2));
                cursor=end;
            }
            assert(!strcmp(cursor,"\n"));
            vooc->active=vooc->captured=vphy->active=vphy->captured=false;
        }
    }else{
        puc_kp_ok=true;acol_monitor=1;
        assert(command("14 1 0 4540 0 0 1500 0",NULL));
        if(acol_proto==8){
            assert(command("8 1 2 4540 0 0 0 0",NULL));
            assert(command("8 1 1 4540 0 1 0 0",NULL));
            assert(!command("8 1 1 4540 0 0 0 0",NULL));
            pps55_session();
        }else{
            pdo_kp_ok=true;
            assert(command("15 1 2 4550 0 1 0 6400",NULL));
            assert(!command("15 1 2 4550 0 1 0 0",NULL)&&pdo_hook);
        }
        assert(full_hook&&!svooc_full_hook&&ladder_hook);
    }
    now=11*NSEC_PER_SEC;timeout(NULL);assert(!retired);
    now=12*NSEC_PER_SEC;timeout(NULL);assert(retired&&unregistered>0);
    if(!strcmp(argv[1],"8"))assert(third==8000&&neighbor==13000&&!pps_ocp.active&&!pps_ocp.target);
    assert(!acol_proto&&!svooc_ibus_ma&&!full_hook&&!ladder_hook&&!pdo_hook);
    assert(command(argv[1],NULL)!=0);
    assert(command("0",NULL)==0);
    assert(state(buf,NULL)>0);
    printf("Protocol %s released: %s",argv[1],buf);
    acol_exit();
    return 0;
}
