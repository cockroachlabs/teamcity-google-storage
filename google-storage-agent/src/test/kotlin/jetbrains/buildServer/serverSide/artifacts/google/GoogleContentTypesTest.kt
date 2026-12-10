

package jetbrains.buildServer.serverSide.artifacts.google

import org.testng.Assert.assertEquals
import org.testng.annotations.DataProvider
import org.testng.annotations.Test

class GoogleContentTypesTest {
    @DataProvider
    fun fileNames(): Array<Array<Any?>> = arrayOf(
        arrayOf("test.log", GoogleContentTypes.TEXT_PLAIN_UTF8),
        arrayOf("TEST.LOG", GoogleContentTypes.TEXT_PLAIN_UTF8),
        arrayOf("logs/cockroach.n1.ubuntu.2026-12-09T17_00_00Z.012345.log", GoogleContentTypes.TEXT_PLAIN_UTF8),
        arrayOf("prefix/123/artifacts\\run_1.stderr", GoogleContentTypes.TEXT_PLAIN_UTF8),
        arrayOf("dmesg.txt", GoogleContentTypes.TEXT_PLAIN_UTF8),
        arrayOf("roachtest.yaml", GoogleContentTypes.TEXT_PLAIN_UTF8),
        arrayOf("cockroach.log.gz", null),
        arrayOf("stats.json", null),
        arrayOf("debug.zip", null),
        arrayOf("index.html", null),
        arrayOf("logs.log/data.bin", null),
        arrayOf("Makefile", null),
        arrayOf("trailing.", null)
    )

    @Test(dataProvider = "fileNames")
    fun getTextContentType(fileName: String, expected: String?) {
        assertEquals(GoogleContentTypes.getTextContentType(fileName), expected)
    }
}
