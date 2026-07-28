package com.github.jaui.wgtun.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Covers the seam between a picked document and [ConfigImporter]: resolving the Uri through
 * `ContentResolver` and working out a display name.
 *
 * The system file picker itself is not automated — that one tap stays manual. Everything on
 * this side of it is exercised here.
 */
@RunWith(AndroidJUnit4::class)
class ImportUriTest {

    private lateinit var context: Context

    private val conf = """
        [Interface]
        PrivateKey = iCFgKn0uJqTMlbCkFPoBSK21QpUEbLm/6NgNjWMLXVM=
        Address = 10.10.10.2/32

        [Peer]
        PublicKey = xTIBA5rboUvnH4htodjb6e697QjLERt1NAB4mZqp8Dg=
        AllowedIPs = 10.10.10.0/24
        Endpoint = vpn.example.net:51820
    """.trimIndent()

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
    }

    private fun writeZip(name: String, vararg entries: Pair<String, String>): Uri {
        val file = File(context.cacheDir, name)
        ZipOutputStream(file.outputStream()).use { zip ->
            entries.forEach { (entryName, content) ->
                zip.putNextEntry(ZipEntry(entryName))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }
        return Uri.fromFile(file)
    }

    /** The same resolution MainScreen performs on the picked document. */
    private fun displayName(uri: Uri): String? =
        context.contentResolver
            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
            ?: uri.lastPathSegment?.substringAfterLast('/')

    @Test
    fun aZipIsReadThroughTheContentResolver() {
        val uri = writeZip("export.zip", "home.conf" to conf, "office.conf" to conf)

        val result = context.contentResolver.openInputStream(uri)!!.use {
            ConfigImporter.import(it, displayName(uri))
        }

        assertEquals(2, result.usable.size)
        assertEquals(setOf("home", "office"), result.usable.map { it.name }.toSet())
    }

    @Test
    fun aBareConfFallsBackToTheFileNameForTheTunnelName() {
        // No DocumentsProvider behind a file:// Uri, so the query returns null and the name has
        // to come from the path. That fallback is the whole point of this test.
        val file = File(context.cacheDir, "holiday.conf").apply { writeText(conf) }
        val uri = Uri.fromFile(file)

        val result = context.contentResolver.openInputStream(uri)!!.use {
            ConfigImporter.import(it, displayName(uri))
        }

        assertEquals(1, result.usable.size)
        assertEquals("holiday", result.usable.single().name)
    }

    @Test
    fun theEndpointHostSurvivesTheRoundTrip() {
        val uri = writeZip("export.zip", "home.conf" to conf)

        val result = context.contentResolver.openInputStream(uri)!!.use {
            ConfigImporter.import(it, displayName(uri))
        }

        assertEquals("vpn.example.net", result.usable.single().endpointHost)
        assertTrue(result.usable.single().originalText.contains("[Interface]"))
    }
}
