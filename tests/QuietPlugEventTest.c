/* Host regression: uses the same classifier and quiet poll loop as the daemon. */
#include "../daemon/src/wait.c"
#include <assert.h>
#define MSG(x) "SUBSYSTEM=power_supply\0" x
#define EVT(x) power_event(MSG(x),sizeof(MSG(x)))
int main(void){
    assert(EVT("POWER_SUPPLY_ONLINE=1")&WAIT_INPUT_ACTIVE);
    assert(EVT("POWER_SUPPLY_ONLINE=2")&WAIT_INPUT_ACTIVE);
    assert(EVT("POWER_SUPPLY_STATUS=Charging")&WAIT_INPUT_ACTIVE);
    assert(!(EVT("POWER_SUPPLY_ONLINE=0\0POWER_SUPPLY_STATUS=Charging")&WAIT_INPUT_ACTIVE));
    assert(!(EVT("POWER_SUPPLY_STATUS=Full")&WAIT_INPUT_ACTIVE));
    assert(!(EVT("POWER_SUPPLY_ONLINE=-1")&WAIT_INPUT_ACTIVE));
    assert(!(EVT("POWER_SUPPLY_ONLINE=")&WAIT_INPUT_ACTIVE));
    assert(!(EVT("POWER_SUPPLY_SCOPE=Device\0POWER_SUPPLY_ONLINE=1")&WAIT_INPUT_ACTIVE));
    assert(!(EVT("ACTION=remove\0POWER_SUPPLY_ONLINE=1")&WAIT_INPUT_ACTIVE));
    int sockets[2];assert(!socketpair(AF_UNIX,SOCK_DGRAM|SOCK_NONBLOCK,0,sockets));
    events=sockets[0];notify=eventfd(0,EFD_NONBLOCK);assert(notify>=0);
    timer=timerfd_create(CLOCK_BOOTTIME,TFD_NONBLOCK);assert(timer>=0);
    // No alarm and no deadline: offline noise is consumed without a wake event for Java.
    // Send the actual positive event separately so that batching can't mask a failure.
    pid_t child=fork();assert(child>=0);
    if(!child){
        const char offline[]=MSG("POWER_SUPPLY_ONLINE=0");
        const char active[]=MSG("POWER_SUPPLY_ONLINE=1");
        for(int i=0;i<4;i++){assert(send(sockets[1],offline,sizeof(offline),0)>0);usleep(10000);}
        assert(send(sockets[1],active,sizeof(active),0)>0);_exit(0);
    }
    int result=Java_cn_astriafr_acobattery_daemon_Main_waitEvent(NULL,NULL,INT64_MAX,INT64_MAX,0,INT64_MAX,1,0);
    assert(result==(WAIT_POWER|WAIT_INPUT_ACTIVE));
    struct itimerspec it;assert(!timerfd_gettime(timer,&it)&&it.it_value.tv_sec==0&&it.it_value.tv_nsec==0);
    puts("QuietPlugEventTest OK");return 0;
}
