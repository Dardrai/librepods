package me.kavishdevar.librepods.shizuku

import android.os.Process
import java.lang.reflect.Modifier

internal class MediaRuntimeUnavailableException(cause: Exception) :
    IllegalStateException("Media session runtime is unavailable", cause)

/** libsu uses systemMain(), but this APK-owned UID-0 client is not system_server. */
internal object RootAppProcess {
    /** app_process skips the normal app's per-process media initialization. */
    @JvmStatic @JvmOverloads @Synchronized
    fun prepareMedia(uid: Int = Process.myUid(), initializerClass: Class<*>? = null, managerClass: Class<*>? = null) {
        ShellAudioContext.packageForUid(uid)
        try {
            val initializer = initializerClass ?: Class.forName("android.media.MediaFrameworkPlatformInitializer")
            val manager = managerClass ?: Class.forName("android.media.MediaServiceManager")
            val getter = initializer.getMethod("getMediaServiceManager")
            check(Modifier.isStatic(getter.modifiers) && getter.returnType == manager)
            if (getter.invoke(null) != null) return
            val setter = initializer.getMethod("setMediaServiceManager", manager)
            check(Modifier.isStatic(setter.modifiers) && setter.returnType == Void.TYPE)
            val created = manager.getConstructor().newInstance()
            setter.invoke(null, created)
            check(getter.invoke(null) === created)
        } catch (failure: Exception) {
            throw MediaRuntimeUnavailableException(failure)
        }
    }
}
