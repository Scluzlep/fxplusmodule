package com.scluzlep.fxplusmodule.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Modifier
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CustomTabsShimDexTest {

    @Test
    fun compiledCustomTabsShimDexContainsRequiredClassesMethodsAndConcreteServiceConn() {
        val dexFile = resolveGeneratedShimDex()
        assertTrue("Expected compiled shim dex at ${dexFile.absolutePath}", dexFile.isFile && dexFile.length() > 100L)

        val dex = dexFile.readBytes()
        assertEquals("dex\n", String(dex, 0, 4, Charsets.US_ASCII))

        val stringIdsSize = u32(dex, 56)
        val stringIdsOff = u32(dex, 60)
        val typeIdsSize = u32(dex, 64)
        val typeIdsOff = u32(dex, 68)
        val protoIdsOff = u32(dex, 76)
        val fieldIdsSize = u32(dex, 80)
        val fieldIdsOff = u32(dex, 84)
        val methodIdsSize = u32(dex, 88)
        val methodIdsOff = u32(dex, 92)
        val classDefsSize = u32(dex, 96)
        val classDefsOff = u32(dex, 100)

        fun readUleb128(start: Int): Pair<Int, Int> {
            var res = 0
            var shift = 0
            var pos = start
            while (true) {
                val b = dex[pos++].toInt() and 0xFF
                res = res or ((b and 0x7F) shl shift)
                if ((b and 0x80) == 0) break
                shift += 7
            }
            return res to pos
        }

        fun getStr(idx: Int): String {
            val sOff = u32(dex, stringIdsOff + idx * 4)
            val (_, dataStart) = readUleb128(sOff)
            var end = dataStart
            while (dex[end].toInt() != 0) end++
            return String(dex, dataStart, end - dataStart, Charsets.UTF_8)
        }

        fun getType(idx: Int): String = getStr(u32(dex, typeIdsOff + idx * 4))

        fun getProto(idx: Int): String {
            val pBase = protoIdsOff + idx * 12
            val ret = getType(u32(dex, pBase + 4))
            val paramsOff = u32(dex, pBase + 8)
            val params = buildString {
                if (paramsOff != 0) {
                    val count = u32(dex, paramsOff)
                    for (j in 0 until count) {
                        val tIdx = u16(dex, paramsOff + 4 + j * 2)
                        append(getType(tIdx))
                    }
                }
            }
            return "($params)$ret"
        }

        val definedClasses = LinkedHashMap<String, Int>()
        for (i in 0 until classDefsSize) {
            val base = classDefsOff + i * 32
            val clsIdx = u32(dex, base)
            val access = u32(dex, base + 4)
            definedClasses[getType(clsIdx)] = access
        }

        val requiredClasses = listOf(
            "Landroidx/browser/customtabs/CustomTabsCallback;",
            "Landroidx/browser/customtabs/CustomTabsSession;",
            "Landroidx/browser/customtabs/CustomTabsServiceConnection;",
            "Landroidx/browser/customtabs/CustomTabsClient;",
            "Landroidx/browser/customtabs/CustomTabsIntent;",
            "Landroidx/browser/customtabs/CustomTabsIntent\$Builder;"
        )
        for (req in requiredClasses) {
            assertTrue("Missing class $req in shim dex", definedClasses.containsKey(req))
        }
        val connAccess = definedClasses.getValue("Landroidx/browser/customtabs/CustomTabsServiceConnection;")
        assertEquals(0, connAccess and Modifier.ABSTRACT)

        val methods = HashSet<String>()
        for (i in 0 until methodIdsSize) {
            val base = methodIdsOff + i * 8
            val cls = getType(u16(dex, base))
            val proto = getProto(u16(dex, base + 2))
            val name = getStr(u32(dex, base + 4))
            methods.add("$cls->$name$proto")
        }

        val requiredMethods = listOf(
            "Landroidx/browser/customtabs/CustomTabsClient;->bindCustomTabsService(Landroid/content/Context;Ljava/lang/String;Landroidx/browser/customtabs/CustomTabsServiceConnection;)Z",
            "Landroidx/browser/customtabs/CustomTabsClient;->newSession(Landroidx/browser/customtabs/CustomTabsCallback;)Landroidx/browser/customtabs/CustomTabsSession;",
            "Landroidx/browser/customtabs/CustomTabsIntent\$Builder;-><init>(Landroidx/browser/customtabs/CustomTabsSession;)V",
            "Landroidx/browser/customtabs/CustomTabsIntent\$Builder;->build()Landroidx/browser/customtabs/CustomTabsIntent;",
            "Landroidx/browser/customtabs/CustomTabsSession;->mayLaunchUrl(Landroid/net/Uri;Landroid/os/Bundle;Ljava/util/List;)Z",
            "Landroidx/browser/customtabs/CustomTabsServiceConnection;-><init>()V"
        )
        for (req in requiredMethods) {
            assertTrue("Missing method $req in shim dex (stringIds=$stringIdsSize, typeIds=$typeIdsSize)", methods.contains(req))
        }

        val fields = HashSet<String>()
        for (i in 0 until fieldIdsSize) {
            val base = fieldIdsOff + i * 8
            val cls = getType(u16(dex, base))
            val type = getType(u16(dex, base + 2))
            val name = getStr(u32(dex, base + 4))
            fields.add("$cls->$name:$type")
        }
        assertTrue(fields.contains("Landroidx/browser/customtabs/CustomTabsIntent;->intent:Landroid/content/Intent;"))
    }

    private fun resolveGeneratedShimDex(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        val candidates = listOf(
            File(cwd, "build/generated/customtabsShimAssets/customtabs_shim.dex"),
            File(cwd, "app/build/generated/customtabsShimAssets/customtabs_shim.dex")
        )
        return candidates.firstOrNull { it.isFile } ?: candidates.first()
    }

    private fun u16(buf: ByteArray, off: Int): Int =
        ByteBuffer.wrap(buf, off, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF

    private fun u32(buf: ByteArray, off: Int): Int =
        ByteBuffer.wrap(buf, off, 4).order(ByteOrder.LITTLE_ENDIAN).int
}
