package cn.astriafr.acobattery.common;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.json.*;

/** Common package rule tests: performance monitor state, process deadlines, recording gate, quick tiles and history snapshots. */
public final class CommonRulesTest {
    static void check(boolean value){if(!value)throw new AssertionError();}

    static void powerDisplayState(){
        PowerDisplayState display=new PowerDisplayState(false);
        check(!display.performanceDue(0)&&!display.batteryDue(0)&&display.deadline(true)==Long.MAX_VALUE);
        display.enabled=true;
        check(display.performanceDue(1000)&&display.batteryDue(1000));
        display.performanceSampled(1000,700);
        display.batterySampled(1000,10000);
        check(display.deadline(true)==1700&&!display.performanceDue(1699)&&display.performanceDue(1700));
        check(!display.batteryDue(10999)&&display.batteryDue(11000));
        check(display.deadline(false)==Long.MAX_VALUE&&display.deadline(true,false,true)==11000);
        display.refreshPerformance();check(display.performanceDue(1001)&&!display.batteryDue(1001));
        display.refresh();check(display.performanceDue(12000)&&display.batteryDue(12000));

        // Fixed-width formatting transitions, overflow/NaN and signed zero normalization.
        check(PowerDisplayState.fps(0).equals("0")&&PowerDisplayState.fps(999.5).equals("—")&&PowerDisplayState.fps(Double.NaN).equals("—"));
        check(PowerDisplayState.frequency(10000).equals("—"));
        check(PowerDisplayState.power(9.999).equals("10.0")&&PowerDisplayState.power(-12.345).equals("12.3")&&PowerDisplayState.power(100.23).equals("100"));
        check(PowerDisplayState.power(-0.0).equals("0.00")&&PowerDisplayState.power(Double.NaN).equals("—"));
        check(PowerDisplayState.temperature(-6.6).equals("6.6"));
        check(PowerDisplayState.sign(-1,true).equals("−")&&PowerDisplayState.sign(1,true).equals("+")&&PowerDisplayState.sign(-0.0,true).isEmpty());
        display.enabled=false;check(display.deadline(true)==Long.MAX_VALUE);
    }

    static final class Child extends Process {
        final byte[] output;final boolean exit;boolean destroyed;long wait;
        Child(String output,boolean exit)throws Exception{this.output=output.getBytes("UTF-8");this.exit=exit;}
        public InputStream getInputStream(){return new ByteArrayInputStream(output);}
        public InputStream getErrorStream(){return new ByteArrayInputStream(new byte[0]);}
        public OutputStream getOutputStream(){return new ByteArrayOutputStream();}
        public int waitFor(){throw new AssertionError("Unbounded wait");}
        public boolean waitFor(long timeout,TimeUnit unit){wait=unit.toMillis(timeout);return exit;}
        public int exitValue(){if(!exit&&!destroyed)throw new IllegalThreadStateException();return 0;}
        public boolean isAlive(){return !exit&&!destroyed;}
        public void destroy(){destroyed=true;}
    }

    static void processResponse()throws Exception{
        int left=OperationTimeout.remaining(OperationTimeout.deadline());
        check(left>0&&left<=OperationTimeout.MAX_MS);
        check(OperationTimeout.remaining(System.nanoTime()+30_000_000_000L)==OperationTimeout.MAX_MS);
        try{OperationTimeout.remaining(System.nanoTime()-1);throw new AssertionError();}catch(java.net.SocketTimeoutException expected){}

        Child good=new Child("ok",true);ProcessResponse reply=ProcessResponse.read(good,OperationTimeout.deadline(),64);
        check(reply.text.equals("ok")&&reply.code==0&&good.wait>0&&good.wait<=OperationTimeout.MAX_MS);
        Child stuck=new Child("",false);
        try{ProcessResponse.read(stuck,OperationTimeout.deadline(),64);throw new AssertionError();}catch(java.net.SocketTimeoutException expected){}
        check(stuck.destroyed&&stuck.wait<=OperationTimeout.MAX_MS);
        try{ProcessResponse.read(new Child("large",true),OperationTimeout.deadline(),1);throw new AssertionError();}catch(IOException expected){}
    }

    static void rejectedGate(File data,double rm,double pct)throws Exception{
        try{RecordingGate.enable(data,rm,pct);throw new AssertionError("Unavailable readings enabled recording");}
        catch(IOException expected){}
        check(new File(data,RecordingGate.DISABLED).isFile());
    }

    static void recordingGate()throws Exception{
        Path root=Files.createTempDirectory("acol-recording-gate-");File data=root.toFile();
        try{
            Files.write(root.resolve("records.db"),new byte[]{1,2,3});
            check(!RecordingGate.problem(Double.NaN,Double.NaN).isEmpty());
            RecordingGate.pause(data,RecordingGate.problem(Double.NaN,50));
            check(new File(data,RecordingGate.DISABLED).isFile()&&new File(data,RecordingGate.PROBLEM).isFile());
            // Valid readings alone never clear the persisted pause switch.
            check(RecordingGate.problem(5000,80).isEmpty()&&new File(data,RecordingGate.DISABLED).isFile());
            rejectedGate(data,Double.NaN,80);rejectedGate(data,5000,Double.NaN);rejectedGate(data,-1,50);rejectedGate(data,5000,101);
            RecordingGate.enable(data,5000,80);
            check(!new File(data,RecordingGate.DISABLED).exists()&&!new File(data,RecordingGate.PROBLEM).exists());
            check(RecordingGate.problem(0,0).isEmpty()&&RecordingGate.problem(5600,100).isEmpty());
            check(Arrays.equals(Files.readAllBytes(root.resolve("records.db")),new byte[]{1,2,3}));
        }finally{try(java.util.stream.Stream<Path> files=Files.walk(root)){for(Path p:(Iterable<Path>)files.sorted(Comparator.reverseOrder())::iterator)Files.delete(p);}}
    }

    static void quickSettings()throws Exception{
        JSONObject state=new JSONObject().put("ok",true).put("fastEnabled",false).put("recordingEnabled",true).put("powerDisplayEnabled",true);
        check(!QuickTileState.read(state,true).enabled&&QuickTileState.read(state,true).available);
        check(QuickTileState.read(state,false).enabled);
        state.put("recordingEnabled",false);check(QuickTileState.read(state,true).available&&QuickTileState.read(state,false).available);
        state.put("fastEnabled",true);check(QuickTileState.read(state,true).available&&QuickTileState.read(state,true).enabled);
        state.put("powerDisplayError","unavailable");check(QuickTileState.read(state,false).enabled&&!QuickTileState.read(state,false).subtitle.isEmpty());
        for(JSONObject bad:new JSONObject[]{null,new JSONObject(),new JSONObject().put("ok",true).put("fastEnabled","true")})
            try{QuickTileState.read(bad,true);throw new AssertionError("Unknown state accepted");}catch(IOException expected){}
        check(QuickTileState.command(true,true).equals("set_fast 1")&&QuickTileState.command(true,false).equals("set_fast 0"));
        check(QuickTileState.command(false,true).equals("set_power_display 1")&&QuickTileState.command(false,false).equals("set_power_display 0"));

        JSONObject accelerationStatus=new JSONObject().put("ok",true)
            .put("nodes",new JSONObject().put("COOL_DOWN",new JSONObject().put("forced",true).put("forceValue",0)));
        QuickTileState missingAcceleration=QuickTileState.readChargingAcceleration(accelerationStatus);
        check(!missingAcceleration.available&&!missingAcceleration.enabled);
        JSONObject acceleration=new JSONObject().put("enabled",false).put("available",true);
        accelerationStatus.put("chargeThermal",acceleration);
        QuickTileState disabledAcceleration=QuickTileState.readChargingAcceleration(accelerationStatus);
        check(disabledAcceleration.available&&!disabledAcceleration.enabled&&disabledAcceleration.subtitle.isEmpty());
        acceleration.put("startIssue","请断开充电器后开启");
        QuickTileState blocked=QuickTileState.readChargingAcceleration(accelerationStatus);
        check(!blocked.available&&!blocked.enabled&&blocked.subtitle.equals("请断开充电器后开启"));
        acceleration.put("enabled",true);
        check(QuickTileState.readChargingAcceleration(accelerationStatus).enabled&&
            QuickTileState.readChargingAcceleration(accelerationStatus).available);
        acceleration.remove("startIssue");
        acceleration.put("available",false).put("unavailableReason","接口缺失");
        QuickTileState enabledWithMissingInterface=QuickTileState.readChargingAcceleration(accelerationStatus);
        check(enabledWithMissingInterface.available&&enabledWithMissingInterface.enabled);
        acceleration.put("enabled",false);
        QuickTileState unsupportedAcceleration=QuickTileState.readChargingAcceleration(accelerationStatus);
        check(!unsupportedAcceleration.available&&!unsupportedAcceleration.enabled&&!unsupportedAcceleration.subtitle.isEmpty());
        check(QuickTileState.chargingAccelerationCommand(true).equals("set_charge_thermal 1"));
        check(QuickTileState.chargingAccelerationCommand(false).equals("set_charge_thermal 0"));

        JSONObject ufcsStock=new JSONObject().put("ok",true).put("nodes",new JSONObject().put("UFCS_DISABLE",new JSONObject().put("forced",false).put("forceValue",0)));
        QuickTileState udStock=QuickTileState.readUfcsDisable(ufcsStock);check(udStock.available&&!udStock.enabled&&udStock.subtitle.isEmpty());
        JSONObject ufcsZeroForced=new JSONObject().put("ok",true).put("nodes",new JSONObject().put("UFCS_DISABLE",new JSONObject().put("forced",true).put("forceValue",0)));
        QuickTileState udZero=QuickTileState.readUfcsDisable(ufcsZeroForced);check(udZero.available&&!udZero.enabled&&udZero.subtitle.isEmpty());
        JSONObject ufcsActive=new JSONObject().put("ok",true).put("nodes",new JSONObject().put("UFCS_DISABLE",new JSONObject().put("forced",true).put("forceValue",1)));
        QuickTileState udActive=QuickTileState.readUfcsDisable(ufcsActive);check(udActive.available&&udActive.enabled&&udActive.subtitle.isEmpty());
        JSONObject ufcsMissing=new JSONObject().put("ok",true).put("nodes",new JSONObject().put("UFCS_DISABLE",new JSONObject().put("missing",true)));
        QuickTileState udMissing=QuickTileState.readUfcsDisable(ufcsMissing);check(!udMissing.available&&!udMissing.enabled&&!udMissing.subtitle.isEmpty());
        JSONObject ufcsCtrlMissing=new JSONObject().put("ok",true).put("nodes",new JSONObject().put("UFCS_DISABLE",new JSONObject().put("controlMissing",true)));
        QuickTileState udCtrlMissing=QuickTileState.readUfcsDisable(ufcsCtrlMissing);check(!udCtrlMissing.available&&!udCtrlMissing.enabled&&!udCtrlMissing.subtitle.isEmpty());
        JSONObject ufcsUnreadable=new JSONObject().put("ok",true).put("nodes",new JSONObject().put("UFCS_DISABLE",new JSONObject()));
        QuickTileState udUnreadable=QuickTileState.readUfcsDisable(ufcsUnreadable);check(!udUnreadable.available&&!udUnreadable.enabled&&!udUnreadable.subtitle.isEmpty());
        for(JSONObject bad:new JSONObject[]{null,new JSONObject(),new JSONObject().put("ok",true)})
            try{QuickTileState.readUfcsDisable(bad);throw new AssertionError("Unknown UFCS disable state accepted");}catch(IOException expected){}
        check(QuickTileState.ufcsDisableCommand(true).equals("set_oplus_vote UFCS_DISABLE 1"));
        check(QuickTileState.ufcsDisableCommand(false).equals("set_oplus_vote UFCS_DISABLE stock"));
    }

    static boolean green(JSONObject snapshot,String key)throws Exception{
        JSONArray a=snapshot.getJSONArray("nearActual");
        for(int i=0;i<a.length();i++)if(key.equals(a.getString(i)))return true;
        return false;
    }

    static void batteryHistorySnapshot()throws Exception{
        JSONArray table=new JSONArray().put(new JSONObject().put("cutoffMv",3000).put("fccOffset",800).put("sohOffset",3)).put(new JSONObject().put("cutoffMv",3150).put("fccOffset",1000).put("sohOffset",7));
        JSONObject source=new JSONObject().put("cycles",480).put("qmax",6200).put("fcc",6100).put("rawFcc",5800).put("soh",99).put("rawSoh",94.5).put("cutoffMv",3150).put("designCapacity",6500).put("coefficients",table).put("serial","private");
        JSONObject saved=BatteryHistorySnapshot.capture(source);
        check(!saved.getBoolean("noCompensation")&&!green(saved,"qmax")&&green(saved,"rawFcc")&&!green(saved,"fcc"));
        check(!saved.has("serial")&&!saved.has("coefficients")&&BatteryHistorySnapshot.trustedFcc(saved)==5800);
        // Frozen snapshot is unaffected by later source mutations.
        source.put("qmax",1).put("cutoffMv",2900);check(!saved.has("qmax")&&saved.getInt("cutoffMv")==3150);

        source.put("qmax",6200);JSONObject low=BatteryHistorySnapshot.capture(source);
        check(low.getBoolean("noCompensation")&&green(low,"fcc")&&!green(low,"rawFcc"));
        check(BatteryHistorySnapshot.trustedFcc(low)==6100&&BatteryHistorySnapshot.trustedFcc(new JSONObject().put("fcc",6000))==null);

        JSONObject unknownTable=BatteryHistorySnapshot.capture(new JSONObject().put("qmax",6200).put("fcc",6100).put("cutoffMv",3150).put("coefficients",new JSONArray()));
        check(!unknownTable.getBoolean("noCompensation")&&!green(unknownTable,"fcc")&&!green(unknownTable,"rawFcc"));

        source.put("cutoffMv",3150).put("rawFcc",JSONObject.NULL).put("rawFccAbove",5700);
        JSONObject bounded=BatteryHistorySnapshot.capture(source);
        check(green(bounded,"rawFcc")&&BatteryHistorySnapshot.fccLowerBound(bounded)==5700&&BatteryHistorySnapshot.fccLowerBound(low)==null);

        JSONObject limitedSource=new JSONObject().put("qmax",6002).put("fcc",5728).put("rawFcc",JSONObject.NULL).put("soh",99).put("rawSoh",JSONObject.NULL).put("cutoffMv",2850).put("designCapacity",6500).put("noCompensation",true).put("compensationFloorConfirmed",false).put("coefficients",new JSONArray().put(new JSONObject().put("cutoffMv",3000).put("fccOffset",800).put("sohOffset",3)));
        JSONObject limitedSaved=BatteryHistorySnapshot.capture(limitedSource);
        check(limitedSaved.getBoolean("noCompensation")&&limitedSaved.getInt("fccAbove")==5728&&BatteryHistorySnapshot.fccLowerBound(limitedSaved)==5728);
        limitedSource.put("compensationFloorConfirmed",true);
        check(!BatteryHistorySnapshot.capture(limitedSource).has("fccAbove"));

        // A direct reading wins even when the compensation table is missing or only yields a bound.
        for(JSONObject previous:new JSONObject[]{source,limitedSource,new JSONObject()}){
            JSONObject direct=BatteryHistorySnapshot.capture(new JSONObject(previous.toString()).put("battFcc",5374).put("battSoh",93));
            check(direct.getInt("battSoh")==93&&green(direct,"battFcc")&&!green(direct,"fcc")&&!green(direct,"rawFcc"));
            check(BatteryHistorySnapshot.trustedFcc(direct)==5374&&BatteryHistorySnapshot.fccLowerBound(direct)==null);
            check(!direct.has("fccAbove")&&!direct.has("rawFccAbove"));
        }
        JSONObject missing=BatteryHistorySnapshot.capture(new JSONObject(source.toString()).put("battFcc",0));
        check(!missing.has("battFcc")&&BatteryHistorySnapshot.fccLowerBound(missing)==5700);
        JSONObject estimated=new JSONObject(source.toString()).put("estimatedFcc",6020).put("fccErrorPct",1.2);
        JSONObject result=BatteryHistorySnapshot.capture(estimated);
        check(BatteryHistorySnapshot.trustedFcc(result)==6020&&BatteryHistorySnapshot.fccLowerBound(result)==null);
        check(result.getDouble("fccErrorPct")==1.2&&result.isNull("battFcc"));
        check(BatteryHistorySnapshot.trustedFcc(BatteryHistorySnapshot.capture(estimated.put("battFcc",6100)))==6100);
        estimated.remove("battFcc");
        result=BatteryHistorySnapshot.capture(estimated.put("fccErrorPct",3.01));
        check(result.has("estimatedFcc")&&BatteryHistorySnapshot.trustedFcc(result)==null&&BatteryHistorySnapshot.fccLowerBound(result)==null);

        source.put("tailRm",6040);JSONObject manual=BatteryHistorySnapshot.capture(source);
        check(!manual.has("tailRm"));
        for(JSONObject original:new JSONObject[]{saved,low,bounded,limitedSaved,estimated,new JSONObject().put("battFcc",6100)}){
            JSONObject detail=new JSONObject(original.toString()).put("tailRm",6040).put("recordFcc",6060);
            check(BatteryHistorySnapshot.trustedFcc(detail)==6040&&BatteryHistorySnapshot.fccLowerBound(detail)==null);
            BatteryHistorySnapshot.prepareDetail(detail);
            check(!detail.has("tailRm")&&detail.getInt("mappedFcc")==6040&&detail.isNull("mappedFccAbove"));
            check(detail.getInt("recordFcc")==6060);
        }
        for(Object invalid:new Object[]{0,-1,JSONObject.NULL,"NaN","Infinity"}){
            JSONObject detail=new JSONObject(saved.toString()).put("tailRm",invalid);
            BatteryHistorySnapshot.prepareDetail(detail);
            check(detail.getInt("mappedFcc")==5800&&!detail.has("tailRm"));
        }
        BatteryHistorySnapshot.prepareDetail(low);
        check(low.getInt("mappedFcc")==6100);
        BatteryHistorySnapshot.prepareDetail(bounded);
        check(bounded.isNull("mappedFcc")&&bounded.getInt("mappedFccAbove")==5700);
        BatteryHistorySnapshot.prepareDetail(limitedSaved);
        check(limitedSaved.isNull("mappedFcc")&&limitedSaved.getInt("mappedFccAbove")==5728);
        BatteryHistorySnapshot.prepareDetail(unknownTable);
        check(unknownTable.isNull("mappedFcc")&&unknownTable.isNull("mappedFccAbove"));
        JSONObject modern=BatteryHistorySnapshot.capture(estimated.put("fccErrorPct",1.2));
        check(!modern.has("qmax")&&!green(modern,"qmax"));
        modern.put("qmax",6001);
        BatteryHistorySnapshot.prepareDetail(modern);
        check(!modern.has("qmax")&&!modern.has("mappedFcc")&&modern.getInt("estimatedFcc")==6020&&modern.getDouble("fccErrorPct")==1.2);
    }

    public static void main(String[] args)throws Exception{
        powerDisplayState();
        processResponse();
        recordingGate();
        quickSettings();
        batteryHistorySnapshot();
        System.out.println("CommonRules: display state, process deadlines, recording gate, quick tiles and history snapshots passed");
    }
}
