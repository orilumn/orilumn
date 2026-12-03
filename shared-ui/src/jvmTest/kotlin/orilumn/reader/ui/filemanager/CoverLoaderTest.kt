package orilumn.reader.ui.filemanager

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNull
import org.junit.Test

class CoverLoaderTest {

    /**
     * 字体文件没有封面：第一次读完记为「无封面」，第二次请求必须还是 null。
     * 之前把「无封面」哨兵和图片混存成 Any，第二次请求强转 ImageBitmap 会
     * ClassCastException（字体导入切界面必崩）。
     */
    @Test
    fun `无封面的路径重复请求不抛异常`() = runBlocking {
        val loader = CoverLoader(targetWidth = 64)
        val font = "/no/such/dir/font.otf"
        assertNull(loader.load(font))
        assertNull(loader.load(font))
    }
}
