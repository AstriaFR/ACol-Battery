package cn.astriafr.acobattery.daemon;

/** UI-thread placement in display pixels. Only existing overlay refreshes advance the path. */
final class MonitorPosition {
    static final String SHIFT_KEY="monitor_burn_in_shift", SET_SHIFT="set_monitor_burn_in_shift";
    static final boolean DEFAULT_SHIFT=true;
    static boolean loadShift(String saved){return saved.isEmpty()?DEFAULT_SHIFT:"1".equals(saved);}
    static final long STEP_MS=60_000;
    // Closed path with a one-pixel step on each axis, including the wrap back to the anchor.
    private static final int[] DX={0,1,2,3,2,1,0,-1,-2,-3,-2,-1};
    private static final int[] INSET={0,1,0,1,2,3,2,3,2,1,0,1};
    private long startedAt=-1;
    float anchorX,x,y;

    void reset(){startedAt=-1;}

    void place(int spareWidth,int spareHeight,boolean landscape,boolean bottom,boolean shift,long now){
        int maxX=Math.max(0,spareWidth),maxY=Math.max(0,spareHeight);
        // Keep portrait centering and landscape pixel alignment even with an odd width.
        anchorX=landscape?Math.round(maxX/2f):maxX/2f;
        x=anchorX;
        y=bottom?maxY:0;
        if(!shift){reset();return;}
        if(startedAt<0)startedAt=now;
        int step=(int)(((now-startedAt)/STEP_MS)%DX.length);
        x+=Math.max(-(int)anchorX,Math.min((int)(maxX-anchorX),DX[step]));
        int inset=Math.min(maxY,INSET[step]);
        y+=bottom?-inset:inset;
    }
}
