package orilumn.reader.data.epub

/**
 * 直接按书文件路径取封面图字节（不解码、也不把整本书读进内存）。
 *
 * 文件管理器图标模式要给一屏几十本书各取一张封面：先把整本读成字节、再多写两份临时文件，
 * 遇到几十上百 MB 的书会直接卡住，还会因为临时文件名撞车互相删文件（读到的就是"没有封面"）。
 * 这里只走 zip 随机读：container.xml → OPF → 封面条目。
 *
 * 解析失败、书里没有封面都给 null。
 */
fun readEpubCoverBytes(path: String): ByteArray? = runCatching {
    ZipEpubResourceReader(path).use { reader ->
        val href = EpubParser().parseCoverOnly(reader) ?: return@runCatching null
        reader.readBytes(href)
    }
}.getOrNull()
