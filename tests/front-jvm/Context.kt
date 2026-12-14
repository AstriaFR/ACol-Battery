package android.content

import java.io.File

// Test-only filesystem boundary. Never use the application's database path.
class Context(private val directory:File) {
    val applicationContext get()=this
    fun file(name:String):File {
        require(name.startsWith("front-test-") && File(name).name==name)
        return File(directory,name)
    }
    fun deleteDatabase(name:String)=file(name).delete()
}
