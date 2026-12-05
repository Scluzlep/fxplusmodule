package com.scluzlep.fxplusmodule.xposed

import android.content.pm.ApplicationInfo
import dalvik.system.BaseDexClassLoader
import dalvik.system.InMemoryDexClassLoader
import java.io.File
import java.nio.ByteBuffer
import java.util.zip.ZipFile

/**
 * Injects a minimal `androidx.browser.customtabs.*` DEX shim into the target FX
 * ClassLoader when those classes are stripped from modded/localized builds (e.g. `9108`),
 * preventing `NoClassDefFoundError` when clicking Google Sign-In.
 */
object CustomTabsShimInjector {

    const val TARGET_CHECK_CLASS = "androidx.browser.customtabs.CustomTabsServiceConnection"
    const val SHIM_ASSET_PATH = "assets/customtabs_shim.dex"

    @Volatile
    private var injected = false

    fun ensureInstalled(
        targetClassLoader: ClassLoader,
        moduleAppInfo: ApplicationInfo?,
        onInfo: (String) -> Unit = {},
        onWarn: (String, Throwable?) -> Unit = { _, _ -> }
    ): Boolean {
        if (runCatching { Class.forName(TARGET_CHECK_CLASS, false, targetClassLoader) }.isSuccess) {
            injected = true
            return true
        }

        synchronized(this) {
            if (runCatching { Class.forName(TARGET_CHECK_CLASS, false, targetClassLoader) }.isSuccess) {
                injected = true
                return true
            }

            val dexBytes = loadShimDexBytes(moduleAppInfo)
            if (dexBytes == null || dexBytes.isEmpty()) {
                onWarn("CustomTabs shim dex asset missing ($SHIM_ASSET_PATH)", null)
                return false
            }

            val elementResult = runCatching {
                appendInMemoryDexElements(targetClassLoader, dexBytes)
            }
            if (elementResult.isFailure) {
                val addPathResult = runCatching {
                    appendViaAddDexPath(targetClassLoader, dexBytes)
                }
                if (addPathResult.isFailure) {
                    onWarn(
                        "Failed to inject CustomTabs shim into target ClassLoader",
                        elementResult.exceptionOrNull() ?: addPathResult.exceptionOrNull()
                    )
                    return false
                }
            }

            val ok = runCatching {
                Class.forName(TARGET_CHECK_CLASS, false, targetClassLoader)
            }.isSuccess
            if (ok) {
                injected = true
                onInfo("Injected CustomTabs shim DEX into ${targetClassLoader.javaClass.simpleName}")
            } else {
                onWarn("CustomTabs shim injection finished but $TARGET_CHECK_CLASS is still unresolved", null)
            }
            return ok
        }
    }

    private fun loadShimDexBytes(moduleAppInfo: ApplicationInfo?): ByteArray? {
        val viaLoader = CustomTabsShimInjector::class.java.classLoader
            ?.getResourceAsStream(SHIM_ASSET_PATH)
            ?.use { it.readBytes() }
        if (viaLoader != null && viaLoader.isNotEmpty()) {
            return viaLoader
        }

        val apkPath = moduleAppInfo?.sourceDir?.takeIf { it.isNotBlank() } ?: return null
        return runCatching {
            ZipFile(apkPath).use { zip ->
                val entry = zip.getEntry(SHIM_ASSET_PATH) ?: return@use null
                zip.getInputStream(entry).use { it.readBytes() }
            }
        }.getOrNull()
    }

    private fun appendInMemoryDexElements(targetClassLoader: ClassLoader, dexBytes: ByteArray) {
        val shimLoader = InMemoryDexClassLoader(
            ByteBuffer.wrap(dexBytes),
            targetClassLoader.parent
        )
        val pathListField = BaseDexClassLoader::class.java.getDeclaredField("pathList").apply {
            isAccessible = true
        }
        val targetPathList = pathListField.get(targetClassLoader)
            ?: error("Target ClassLoader pathList is null")
        val shimPathList = pathListField.get(shimLoader)
            ?: error("Shim InMemoryDexClassLoader pathList is null")

        val dexElementsField = targetPathList.javaClass.getDeclaredField("dexElements").apply {
            isAccessible = true
        }
        val targetElements = dexElementsField.get(targetPathList)
            ?: error("Target dexElements is null")
        val shimElements = dexElementsField.get(shimPathList)
            ?: error("Shim dexElements is null")

        val componentType = targetElements.javaClass.componentType
            ?: error("dexElements has no componentType")
        val targetLen = java.lang.reflect.Array.getLength(targetElements)
        val shimLen = java.lang.reflect.Array.getLength(shimElements)
        val combined = java.lang.reflect.Array.newInstance(componentType, targetLen + shimLen)
        System.arraycopy(targetElements, 0, combined, 0, targetLen)
        System.arraycopy(shimElements, 0, combined, targetLen, shimLen)
        dexElementsField.set(targetPathList, combined)
    }

    private fun appendViaAddDexPath(targetClassLoader: ClassLoader, dexBytes: ByteArray) {
        val tmpFile = File.createTempFile("fxplus_customtabs_", ".dex")
        tmpFile.writeBytes(dexBytes)
        tmpFile.setReadOnly()
        val method = BaseDexClassLoader::class.java.getDeclaredMethod("addDexPath", String::class.java).apply {
            isAccessible = true
        }
        method.invoke(targetClassLoader, tmpFile.absolutePath)
    }
}
