package android.database.sqlite

import android.content.Context
import java.sql.*

/** JVM adapter for the subset used by FrontStore. All SQL runs in SQLite. */
abstract class SQLiteOpenHelper(ctx:Context,name:String,factory:Any?,version:Int):AutoCloseable {
    private val file=ctx.file(name)
    private var wal=false
    private val db=lazy {
        val create=!file.exists()
        val db=SQLiteDatabase(DriverManager.getConnection("jdbc:sqlite:"+file.absolutePath))
        if(wal)db.execSQL("PRAGMA journal_mode=WAL")
        if(create)onCreate(db)
        db
    }
    val writableDatabase get()=db.value
    fun setWriteAheadLoggingEnabled(enabled:Boolean){wal=enabled}
    abstract fun onCreate(db:SQLiteDatabase)
    abstract fun onUpgrade(db:SQLiteDatabase,old:Int,new:Int)
    override fun close(){if(db.isInitialized())db.value.close()}
}

class SQLiteDatabase(private val conn:Connection):AutoCloseable {
    private var success=false
    fun inTransaction()=!conn.autoCommit
    fun beginTransaction(){check(!inTransaction());conn.autoCommit=false;success=false}
    fun setTransactionSuccessful(){success=true}
    fun endTransaction(){
        try{if(success)conn.commit() else conn.rollback()}finally{conn.autoCommit=true}
    }
    private fun prepare(sql:String,args:Array<out Any>)=conn.prepareStatement(sql).apply{
        args.forEachIndexed{i,v->setObject(i+1,v)}
    }
    fun execSQL(sql:String,args:Array<out Any> = emptyArray()){prepare(sql,args).use{it.execute()}}
    fun rawQuery(sql:String,args:Array<String>)=Cursor(prepare(sql,args))
    override fun close()=conn.close()
}

class Cursor(private val statement:PreparedStatement):AutoCloseable{
    private val result=statement.executeQuery()
    fun moveToFirst()=result.next()
    fun moveToNext()=result.next()
    fun getInt(i:Int)=result.getInt(i+1)
    fun getLong(i:Int)=result.getLong(i+1)
    fun getString(i:Int):String=result.getString(i+1)
    override fun close()=statement.close()
}
