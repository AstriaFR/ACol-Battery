package cn.astriafr.acobattery.daemon;

import android.content.ComponentName;
import android.view.Display;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

/** Resolves the visible leaf task with focus on the monitor's display. */
final class FocusedTask {
    final int id,userId;
    final ComponentName activity;
    final int windowingMode;

    private FocusedTask(int id,int userId,ComponentName activity,int windowingMode){
        this.id=id;this.userId=userId;this.activity=activity;this.windowingMode=windowingMode;
    }

    static final class Lookup {
        private final Method service,runningTasks,windowingMode;
        private final Field id,focused,visible,activity,legacyDisplayId;

        Lookup()throws ReflectiveOperationException{
            service=Class.forName("android.app.ActivityTaskManager").getMethod("getService");
            Class<?> manager=Class.forName("android.app.IActivityTaskManager");
            Class<?> task=Class.forName("android.app.TaskInfo");
            Method getTasks;
            Field displayId=null;
            try{
                getTasks=manager.getMethod("getTasks",int.class,boolean.class,boolean.class,int.class);
            }catch(NoSuchMethodException missing){
                // Android 13 returns tasks for all displays.
                getTasks=manager.getMethod("getTasks",int.class,boolean.class,boolean.class);
                displayId=task.getField("displayId");
            }
            runningTasks=getTasks;
            legacyDisplayId=displayId;
            id=task.getField("taskId");focused=task.getField("isFocused");
            visible=task.getField("isVisible");activity=task.getField("topActivity");
            windowingMode=task.getMethod("getWindowingMode");
        }

        FocusedTask read()throws ReflectiveOperationException{
            Object manager=service.invoke(null);
            List<?> tasks=(List<?>)(legacyDisplayId==null
                ?runningTasks.invoke(manager,16,false,false,Display.DEFAULT_DISPLAY)
                :runningTasks.invoke(manager,16,false,false));
            for(Object task:tasks){
                if(legacyDisplayId!=null&&legacyDisplayId.getInt(task)!=Display.DEFAULT_DISPLAY)continue;
                ComponentName component=(ComponentName)activity.get(task);
                if(component!=null&&focused.getBoolean(task)&&visible.getBoolean(task)){
                    int user=-1;
                    try{user=task.getClass().getField("userId").getInt(task);}
                    catch(ReflectiveOperationException|SecurityException ignored){}
                    return new FocusedTask(id.getInt(task),user,component,(int)windowingMode.invoke(task));
                }
            }
            return null;
        }
    }
}
