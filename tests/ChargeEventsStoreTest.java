package cn.astriafr.acobattery.daemon;

import java.io.File;
import java.nio.file.Files;
import org.json.JSONArray;
import org.json.JSONObject;
import static cn.astriafr.acobattery.daemon.AdvancedChargePolicy.UFCS;

/** Uses an isolated records.db. */
public final class ChargeEventsStoreTest {
    private static void check(boolean value){if(!value)throw new AssertionError();}
    public static void main(String[] args)throws Exception{
        File dir=Files.createTempDirectory("acol-control-event-").toFile();
        RecordStore store=new RecordStore(dir);
        try(android.database.sqlite.SQLiteDatabase db=store.db){
            store.upgrade();
            db.execSQL("INSERT INTO sessions(id,kind,active) VALUES(1,'charge',1),(2,'charge',0)");
            RecordTrack t=new RecordTrack(false);
            t.session=1;t.state=1;t.startElapsed=9000;
            ChargeEvents log=new ChargeEvents();
            log.applied(9000,UFCS,true,8500,false,false,3930,380,351,"",0);
            for(int i=1;i<=20;i++)log.applied(9000+i*6000,UFCS,true,8500-100*i,true,false,3950,425,370,"",0);
            log.exit(129000,"厂商温区限制");
            store.appendEvents(t,log.drain());
            JSONObject first=store.chargeEvents(1,0);
            JSONArray entries=first.getJSONArray("events");
            check(entries.length()==22&&!first.getBoolean("more"));
            check(entries.getJSONObject(20).getLong("x")==120000&&entries.getJSONObject(21).getLong("x")==120000);
            check(entries.getJSONObject(20).getInt("to_ma")==6500&&entries.getJSONObject(21).isNull("skin"));
            check(store.chargeEvents(1,entries.getJSONObject(20).getLong("seq")).getJSONArray("events").length()==1);
            check(store.chargeEvents(2,0).getJSONArray("events").length()==0);
            for(int i=0;i<140;i++){
                log.applied(130000+i*1000,UFCS,true,4500,false,false,4140,390,370,"",0);
                log.exit(130000+i*1000,"交回");
                store.appendEvents(t,log.drain());
            }
            long cursor=0;
            int total=0;
            while(true){
                JSONObject part=store.chargeEvents(1,cursor);
                JSONArray rows=part.getJSONArray("events");
                for(int i=0;i<rows.length();i++){
                    long seq=rows.getJSONObject(i).getLong("seq");
                    check(seq>cursor);cursor=seq;total++;
                }
                if(!part.getBoolean("more"))break;
            }
            check(total==302);
            var r=new Core.Reading();
            r.online=true;r.elapsed=275000;
            log.observeFloat(t,r,()->"Trickle",()->4530);
            store.appendEvents(t,log.drain());
            check(store.inFloat(1)&&!store.inFloat(2));
            JSONObject fv=store.chargeEvents(1,cursor).getJSONArray("events").getJSONObject(0);
            check("float".equals(fv.getString("kind"))&&fv.getInt("mv")==4530&&fv.getLong("x")==266000);
            var resumed=new RecordTrack(false);
            resumed.session=1;resumed.state=1;resumed.startElapsed=9000;resumed.floating=store.inFloat(1);
            log.observeFloat(resumed,r,()->"Trickle",()->4520);
            check(log.drain().isEmpty());
            String insert="INSERT INTO samples(session,x,current,quality,online) VALUES(1,?,?,?,?)";
            // Last three valid points: 160, 134, 100 mA. Exclude the preceding 220 mA and the exit point.
            Integer[] values={999,60,110,160,67,50,5,-250,null,1000,950};
            for(int i=0;i<values.length;i++)
                db.execSQL(insert,new Object[]{266000+i*1000,values[i],i==3?Core.UNSCALED_CURRENT:0,i==9?0:1});
            r.elapsed=285000;
            log.observeFloat(resumed,r,()->"None",()->4520);
            store.appendEvents(resumed,log.drain());
            check(!store.inFloat(1));
            JSONObject exit=store.chargeEvents(1,fv.getLong("seq")).getJSONArray("events").getJSONObject(0);
            check(exit.getString("kind").equals("float_exit")&&exit.getInt("from_ma")==160&&exit.getLong("x")==276000);
            // Re-entry uses only the new segment, even if fewer than three points qualify.
            r.elapsed=286000;
            log.observeFloat(resumed,r,()->"Trickle",()->4510);
            db.execSQL(insert,new Object[]{277000,70,0,1});
            db.execSQL(insert,new Object[]{278000,125,Core.UNSCALED_CURRENT,1});
            log.exitFloat(resumed,288000);
            store.appendEvents(resumed,log.drain());
            JSONArray part=store.chargeEvents(1,exit.getLong("seq")).getJSONArray("events");
            check(part.length()==2&&part.getJSONObject(1).getInt("from_ma")==140);
            r.elapsed=289000;
            log.observeFloat(resumed,r,()->"Trickle",()->4510);
            log.exitFloat(resumed,290000);
            store.appendEvents(resumed,log.drain());
            check(store.chargeEvents(1,part.getJSONObject(1).getLong("seq")).getJSONArray("events").getJSONObject(1).getInt("from_ma")==0);
            db.execSQL("INSERT INTO sessions(id,kind,active,cell_count) VALUES(3,'charge',1,1)");
            var single=new RecordTrack(false);
            single.session=3;single.state=1;single.startElapsed=r.elapsed;
            log.observeFloat(single,r,()->"Trickle",()->4510);
            db.execSQL("INSERT INTO samples(session,x,current,quality,online) VALUES(3,0,320,?,1),(3,100,20,?,1)",
                new Object[]{Core.HALF_CHARGE_CURRENT,Core.HALF_CHARGE_CURRENT});
            log.exitFloat(single,r.elapsed+200);
            store.appendEvents(single,log.drain());
            check(store.chargeEvents(3,0).getJSONArray("events").getJSONObject(1).getInt("from_ma")==160);
            for(int i=0;i<9;i++){
                int id=4+i;
                db.execSQL("INSERT INTO sessions(id,kind,active,cell_count) VALUES(?,'charge',1,?)",new Object[]{id,i==1?1:2});
                var track=new RecordTrack(false);
                track.session=id;track.state=1;track.startElapsed=1000;
                var point=new Core.Reading();
                point.online=true;point.chargingType=UFCS;
                for(int n=0;n<4;n++){
                    if(i==5&&n<2)continue;
                    int x=new int[]{0,2000,5000,8500}[n];
                    int q=i==1?Core.HALF_CHARGE_CURRENT:i==2?Core.UNSCALED_CURRENT:i==3&&n==3?1:0;
                    int high=n==3?4600:n==0?4550:n==1?4512:i==7?4512:i==8?4521:4480;
                    db.execSQL("INSERT INTO samples(session,x,current,quality,online,cell1,cell2,voltage) VALUES(?,?,?,?,1,?,?,?)",
                        new Object[]{id,x,i==6&&n==2?null:n==1?1520:n==0?1990:30,q,
                            n==1?4498:n==2?4100:4050,i==1||i==4?null:high,4505});
                    point.elapsed=track.startElapsed+x;
                    boolean full=n==3;
                    track.protocolFull.observe(point,g->g+": CHG_FULL_VOTER: en="+(full?"1 v=1":"0 v=0"),log);
                }
                store.appendEvents(track,log.drain());
                JSONObject mark=store.chargeEvents(id,0).getJSONArray("events").getJSONObject(0);
                check(mark.getString("kind").equals("protocol_full")&&mark.getInt("x")==8500);
                if(i==3||i==4)check(mark.isNull("mv")&&mark.isNull("from_ma"));
                else{
                    check(mark.getInt("from_ma")==new int[]{3040,760,1520,0,0,60,3980,60,60}[i]);
                    check(mark.getInt("mv")==new int[]{4512,4498,4512,0,0,4480,4550,4512,4521}[i]);
                }
            }
            r.elapsed=291000;r.temp=43.8;
            single.warmEvents.mark("全局",r,log);
            single.warmEvents.mark("PPS",r,log);
            single.warmEvents.mark("HOT",r,log);
            store.appendEvents(single,log.drain());
            var afterRestart=new ChargeWarmEvents();
            store.restoreWarmEvents(3,afterRestart);
            afterRestart.mark("全局",r,log);afterRestart.mark("PPS",r,log);
            afterRestart.mark("HOT",r,log);
            check(log.drain().isEmpty());
            check(store.chargeEvents(3,0).getJSONArray("events").getJSONObject(4).getString("kind").equals("hot"));
            JSONObject warm=store.chargeEvents(3,0).getJSONArray("events").getJSONObject(3);
            check(warm.getString("kind").equals("warm")&&warm.getString("mode").equals("PPS")&&warm.getInt("batt")==438);
            store.deleteSession(1);
            check(!store.inFloat(1)&&store.chargeEvents(1,0).getJSONArray("events").length()==0);
        }
        System.out.println("Charge events: timestamps, live append, record isolation, long list and cascade passed");
    }
}
