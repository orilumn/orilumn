package orilumn.reader.data.opds

import kotlinx.coroutines.runBlocking
import orilumn.reader.data.source.normalizeBookSourceUrl
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpdsParserTest {

    @Test
    fun parsesFeedLevelLogoWithIconFallback() {
        val both = """
            <feed xmlns="http://www.w3.org/2005/Atom">
              <title>t</title>
              <logo>images/logo.png</logo>
              <icon>images/icon.png</icon>
            </feed>
        """.trimIndent()
        assertEquals(
            "http://base/opds/images/logo.png",
            OpdsParser().parse(both, "http://base/opds/").logo,
        )
        val iconOnly = """
            <feed xmlns="http://www.w3.org/2005/Atom">
              <title>t</title>
              <icon>images/icon.png</icon>
            </feed>
        """.trimIndent()
        assertEquals(
            "http://base/opds/images/icon.png",
            OpdsParser().parse(iconOnly, "http://base/opds/").logo,
        )
        val none = """
            <feed xmlns="http://www.w3.org/2005/Atom">
              <title>t</title>
            </feed>
        """.trimIndent()
        assertNull(OpdsParser().parse(none, "http://base/opds/").logo)
    }

    @Test
    fun parsesAtomFeedWithRelativeLinksAndMetadata() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom" xmlns:xlink="http://www.w3.org/1999/xlink">
              <id>urn:root</id>
              <title>我的 &lt;b&gt;书库&lt;/b&gt;</title>
              <updated>2026-12-20T00:00:00Z</updated>
              <link rel="self" href="/opds" type="application/atom+xml"/>
              <entry>
                <id>urn:cat:1</id>
                <title> 分类一 </title>
                <link rel="subsection" href="categories/1" type="application/atom+xml;profile=opds-catalog"/>
                <link rel="alternate" href="categories/1/alternate"/>
                <summary type="html">&lt;p&gt;第一行&lt;/p&gt;&lt;p&gt;第二行&lt;/p&gt;</summary>
                <category term="fiction" label="小说"/>
              </entry>
              <entry>
                <id>urn:book:2</id>
                <title>一本书</title>
                <author><name>作者甲</name></author>
                <author><name>作者乙</name></author>
                <link rel="http://opds-spec.org/acquisition" type="application/epub+zip" href="/download/2.epub"/>
                <link xlink:href="cover/2.jpg" rel="http://opds-spec.org/image" type="image/jpeg"/>
              </entry>
            </feed>
        """.trimIndent()

        val feed = OpdsParser().parse(xml, "https://lib.example/opds/")

        assertEquals("urn:root", feed.id)
        assertEquals("我的 书库", feed.title)
        assertEquals("https://lib.example/opds", feed.links.single().href)
        assertEquals(2, feed.entries.size)

        val cat = feed.entries[0]
        assertEquals("分类一", cat.title)
        assertEquals("https://lib.example/opds/categories/1", cat.navigationHref)
        assertEquals("第一行 第二行", cat.summary)
        assertEquals(listOf("小说"), cat.categories)
        assertTrue(cat.acquisitionLinks.isEmpty())

        val book = feed.entries[1]
        assertEquals("作者甲、作者乙", book.authorText)
        assertNull(book.navigationHref)
        assertEquals("EPUB", book.formatLabel)
        val downloads = book.acquisitionLinks
        assertEquals(1, downloads.size)
        assertEquals("https://lib.example/download/2.epub", downloads.single().href)
        // xlink:href 也能取到，并相对 feed 地址解析成绝对地址。
        val cover = book.links.first { it.rel == "http://opds-spec.org/image" }
        assertEquals("https://lib.example/opds/cover/2.jpg", cover.href)
        // coverHref 走 image rel 链接，地址已解析成绝对。
        assertEquals("https://lib.example/opds/cover/2.jpg", book.coverHref)
    }

    @Test
    fun summaryStripsServerPrependedTagsLine() {
        // 真实形态（Calibre-Web）：RATING/TAGS/SERIES 元数据行塞在 xhtml 正文里、简介在 <p> 中；
        // TAGS 行与 <category> 标签重复，解析时整行删掉，其余（含简介）保留。
        val xml = """
            <feed xmlns="http://www.w3.org/2005/Atom">
              <title>库</title>
              <entry>
                <title>书</title>
                <category scheme="http://www.bisg.org/standards/bisac_subject/index.html" term="科幻" label="科幻"/>
                <content type="xhtml"><div xmlns="http://www.w3.org/1999/xhtml">
                  RATING: ★★★★<br/>
                  TAGS: 科幻, 太空 opera<br/>
                  SERIES: 星渊 [1.00]<br/>
                  <p>这是简介正文。</p>
                </div></content>
              </entry>
            </feed>
        """.trimIndent()
        val entry = OpdsParser().parse(xml, "http://x/opds/").entries.single()
        assertEquals("RATING: ★★★★ SERIES: 星渊 [1.00] 这是简介正文。", entry.summary)
        assertEquals(listOf("科幻"), entry.categories)
    }

    @Test
    fun summaryStripsTagsLineAlsoWhenBreaksAreLiteralText() {
        // 转义 HTML 的正文：<br/> 是字面文本、整段没有换行，也按行切出 TAGS 行删掉，简介保留；
        // 只剩 TAGS 行（没有简介）时删空回 null。
        val xml = """
            <feed xmlns="http://www.w3.org/2005/Atom"><title>t</title><entry><title>b</title>
              <summary type="html">TAGS: a, b&lt;br/&gt;简介正文</summary>
            </entry></feed>
        """.trimIndent()
        assertEquals("简介正文", OpdsParser().parse(xml, "http://x/opds/").entries.single().summary)
        val onlyTags = """
            <feed xmlns="http://www.w3.org/2005/Atom"><title>t</title><entry><title>b</title>
              <summary>TAGS: a, b</summary>
            </entry></feed>
        """.trimIndent()
        assertNull(OpdsParser().parse(onlyTags, "http://x/opds/").entries.single().summary)
    }

    @Test
    fun summaryKeepsTagsMentionedMidLine() {
        // 正文中间出现的「TAGS:」不是元数据行，不误删。
        val xml = """
            <feed xmlns="http://www.w3.org/2005/Atom"><title>t</title><entry><title>b</title>
              <summary>这本书的 TAGS: 见末页</summary>
            </entry></feed>
        """.trimIndent()
        assertEquals("这本书的 TAGS: 见末页", OpdsParser().parse(xml, "http://x/opds/").entries.single().summary)
    }

    @Test
    fun coverHrefPrefersImageThenThumbnail() {
        val image = OpdsLink(rel = "http://opds-spec.org/image", href = "http://x/cover/1", type = "image/jpeg")
        val thumb = OpdsLink(rel = "http://opds-spec.org/image/thumbnail", href = "http://x/thumb/1", type = "image/jpeg")
        val download = OpdsLink(rel = "http://opds-spec.org/acquisition", href = "http://x/dl/1.epub")
        assertEquals("http://x/cover/1", OpdsEntry(title = "t", links = listOf(download, image)).coverHref)
        assertEquals("http://x/cover/1", OpdsEntry(title = "t", links = listOf(image, thumb)).coverHref)
        assertEquals("http://x/cover/1", OpdsEntry(title = "t", links = listOf(thumb, image)).coverHref)
        assertEquals("http://x/thumb/1", OpdsEntry(title = "t", links = listOf(download, thumb)).coverHref)
        assertNull(OpdsEntry(title = "t", links = listOf(download)).coverHref)
        assertNull(OpdsEntry(title = "t").coverHref)
    }

    @Test
    fun epubAcquisitionPicksEpubTypeOnly() {
        val epub = OpdsLink(rel = "http://opds-spec.org/acquisition", href = "http://x/dl/1.epub", type = "application/epub+zip")
        val epubWithParams = OpdsLink(rel = "http://opds-spec.org/acquisition", href = "http://x/dl/2.epub", type = "APPLICATION/EPUB+ZIP; charset=binary")
        val pdf = OpdsLink(rel = "http://opds-spec.org/acquisition", href = "http://x/dl/1.pdf", type = "application/pdf")
        val noType = OpdsLink(rel = "http://opds-spec.org/acquisition", href = "http://x/dl/3")
        // 只认 epub+zip 类型：大小写与分号参数都不影响；PDF/无类型/非 acquisition 都不算。
        assertEquals(epub, OpdsEntry(title = "t", links = listOf(epub)).epubAcquisition)
        assertEquals(epubWithParams, OpdsEntry(title = "t", links = listOf(epubWithParams)).epubAcquisition)
        assertEquals(epub, OpdsEntry(title = "t", links = listOf(pdf, noType, epub)).epubAcquisition)
        assertNull(OpdsEntry(title = "t", links = listOf(pdf, noType)).epubAcquisition)
        assertNull(OpdsEntry(title = "t").epubAcquisition)
        // 非 acquisition rel 的 epub+zip 链接不算下载链接。
        assertNull(OpdsEntry(title = "t", links = listOf(OpdsLink(rel = "alternate", href = "http://x/1.epub", type = "application/epub+zip"))).epubAcquisition)
    }

    @Test
    fun availableFormatsListsAllDownloadFormatsDeduplicated() {
        fun link(rel: String, type: String) = OpdsLink(rel = rel, href = "http://x/dl", type = type)
        val epub = link("http://opds-spec.org/acquisition", "application/epub+zip")
        val pdf = link("http://opds-spec.org/acquisition", "application/pdf; charset=binary")
        val azw = link("http://opds-spec.org/acquisition", "application/vnd.amazon.ebook")
        val cover = link("http://opds-spec.org/image", "image/jpeg")
        // 去重、保持 feed 顺序；非 acquisition 链接不进格式清单。
        assertEquals(
            listOf("EPUB", "PDF", "AZW3"),
            OpdsEntry(title = "t", links = listOf(epub, cover, pdf, epub, azw)).availableFormats,
        )
        // 没有下载链接 → 空清单；formatLabel 仍取首个下载链接的标签。
        assertEquals(emptyList<String>(), OpdsEntry(title = "t").availableFormats)
        assertEquals("PDF", OpdsEntry(title = "t", links = listOf(pdf)).formatLabel)
    }

    @Test
    fun recentlyAddedHintMatchesRecentTitles() {
        // 「最近添加」类分类的标题判定（首次进入的默认落点）：中文「最近」与英文 recent/new 系都认。
        assertTrue(OpdsEntry(title = "最近添加的书籍").recentlyAddedHint)
        assertTrue(OpdsEntry(title = "最近添加").recentlyAddedHint)
        assertTrue(OpdsEntry(title = "Recently Added Books").recentlyAddedHint)
        assertTrue(OpdsEntry(title = "New Releases").recentlyAddedHint)
        // 其他分类不误认。
        assertFalse(OpdsEntry(title = "字母排序书籍").recentlyAddedHint)
        assertFalse(OpdsEntry(title = "热门书籍").recentlyAddedHint)
        assertFalse(OpdsEntry(title = "作者").recentlyAddedHint)
        assertFalse(OpdsEntry(title = "").recentlyAddedHint)
    }

    @Test
    fun singleCharIndexRequiresDominantSingleCharEntries() {
        fun feed(vararg titles: String) = OpdsFeed(entries = titles.map { OpdsEntry(title = it) })
        // 单字条目占绝大多数（≥4/5）才算：字母、数字、汉字都认，标题带空格按 trim 后算。
        assertTrue(feed("A", "B", "C").isSingleCharIndex)
        assertTrue(feed("0", "1", "9").isSingleCharIndex)
        assertTrue(feed("甲", "乙").isSingleCharIndex)
        assertTrue(feed(" A ").isSingleCharIndex)
        // 真实形态：Calibre-Web「字母排序书籍」59 个单字混 1 个「全部」，仍算单字索引。
        val realShape = OpdsFeed(entries = List(59) { OpdsEntry(title = "字") } + OpdsEntry(title = "全部"))
        assertTrue(realShape.isSingleCharIndex)
        // 恰好 4/5 算；再少就不算。
        assertTrue(feed("A", "B", "C", "D", "全部").isSingleCharIndex)
        assertFalse(feed("A", "B", "C", "全部", "热门").isSingleCharIndex)
        // 空目录不算；单字条目少的普通目录不算；空标题按多字算。
        assertFalse(feed().isSingleCharIndex)
        assertFalse(feed("A", "B 类").isSingleCharIndex)
        assertFalse(feed("A", "").isSingleCharIndex)
    }

    @Test
    fun xlinkPrefixedHrefIsRead() {
        val xml = """
            <feed xmlns="http://www.w3.org/2005/Atom" xmlns:xl="http://www.w3.org/1999/xlink">
              <title>库</title>
              <entry>
                <title>子目录</title>
                <link rel="subsection" xl:href="sub/" type="application/atom+xml"/>
              </entry>
            </feed>
        """.trimIndent()

        val feed = OpdsParser().parse(xml, "http://host:8080/opds/")

        assertEquals("http://host:8080/opds/sub/", feed.entries.single().navigationHref)
    }

    @Test
    fun invalidRootOrMalformedXmlIsRejected() {
        val parser = OpdsParser()
        val notFeed = runCatching { parser.parse("<html><body>no</body></html>", "http://x/") }.exceptionOrNull()
        assertTrue(notFeed is OpdsFormatException)
        val malformed = runCatching { parser.parse("<feed><title>broken", "http://x/") }.exceptionOrNull()
        assertTrue(malformed is OpdsFormatException)
    }

    @Test
    fun resolveUrlHandlesAllRelativeForms() {
        val base = "https://example.com:8443/base/dir/feed.xml?x=1#top"
        assertEquals("http://other/a", resolveUrl(base, "http://other/a"))
        assertEquals("https://cdn.example/a", resolveUrl(base, "//cdn.example/a"))
        assertEquals("https://example.com:8443/root?q=2", resolveUrl(base, "/root?q=2"))
        assertEquals("https://example.com:8443/base/dir/next", resolveUrl(base, "next"))
        assertEquals("https://example.com:8443/base/up", resolveUrl(base, "../up"))
        assertEquals("https://example.com:8443/base/dir/", resolveUrl(base, "./"))
        assertEquals("https://example.com:8443/base/dir/feed.xml?y=2", resolveUrl(base, "?y=2"))
        assertEquals("https://example.com:8443/base/dir/feed.xml?x=1#part", resolveUrl(base, "#part"))
    }

    @Test
    fun bookSourceUrlNormalization() {
        assertEquals("http://192.168.1.2:8080/opds", normalizeBookSourceUrl(" 192.168.1.2:8080/opds "))
        assertEquals("https://example.com/", normalizeBookSourceUrl("https://example.com/"))
        assertEquals("HTTP://example.com/opds", normalizeBookSourceUrl("HTTP://example.com/opds"))

        val empty = runCatching { normalizeBookSourceUrl("   ") }.exceptionOrNull()
        assertTrue(empty is IllegalArgumentException)
        val ftp = runCatching { normalizeBookSourceUrl("ftp://example.com/") }.exceptionOrNull()
        assertTrue(ftp is IllegalArgumentException)
        val spaces = runCatching { normalizeBookSourceUrl("http://example.com/a b") }.exceptionOrNull()
        assertTrue(spaces is IllegalArgumentException)
    }

    @Test
    fun clientUsesFinalUrlForRelativeLinksAndReportsFailures() = runBlocking {
        val xml = """
            <feed xmlns="http://www.w3.org/2005/Atom">
              <title>主页</title>
              <entry><title>子目录</title><link rel="subsection" href="sub"/></entry>
            </feed>
        """.trimIndent()
        var seenUrl: String? = null
        var seenUser: String? = null
        var seenPass: String? = null
        val okTransport = object : OpdsHttpTransport {
            override suspend fun get(url: String, username: String?, password: String?): OpdsHttpResult {
                seenUrl = url
                seenUser = username
                seenPass = password
                return OpdsHttpResult.Success(
                    OpdsHttpResponse(200, xml, "application/atom+xml", "https://final.example/opds/"),
                )
            }

            override suspend fun getBytes(url: String, username: String?, password: String?): OpdsBytesResult =
                OpdsBytesResult.Failure("本用例用不到")

            override suspend fun post(
                url: String,
                username: String?,
                password: String?,
                body: String,
                contentType: String,
            ): OpdsHttpResult = OpdsHttpResult.Failure("本用例用不到 post")

            override suspend fun download(
                url: String,
                username: String?,
                password: String?,
                sink: okio.BufferedSink,
                onProgress: (Long, Long?) -> Unit,
            ): OpdsDownloadResult = error("本用例用不到 download")
        }
        val success = OpdsClient(okTransport).fetch("final.example/opds", "alice", "pw")
        assertTrue(success is OpdsFetchResult.Success)
        val loaded = success as OpdsFetchResult.Success
        assertEquals("https://final.example/opds/", loaded.finalUrl)
        assertEquals("https://final.example/opds/sub", loaded.feed.entries.single().navigationHref)
        assertEquals("http://final.example/opds", seenUrl)
        assertEquals("alice", seenUser)
        assertEquals("pw", seenPass)

        val networkFailure = OpdsClient(object : OpdsHttpTransport {
            override suspend fun get(url: String, username: String?, password: String?): OpdsHttpResult =
                OpdsHttpResult.Failure("网络连接失败")

            override suspend fun getBytes(url: String, username: String?, password: String?): OpdsBytesResult =
                OpdsBytesResult.Failure("本用例用不到")

            override suspend fun post(
                url: String,
                username: String?,
                password: String?,
                body: String,
                contentType: String,
            ): OpdsHttpResult = OpdsHttpResult.Failure("本用例用不到 post")

            override suspend fun download(
                url: String,
                username: String?,
                password: String?,
                sink: okio.BufferedSink,
                onProgress: (Long, Long?) -> Unit,
            ): OpdsDownloadResult = error("本用例用不到 download")
        }).fetch("http://x/")
        assertEquals(OpdsFetchResult.Failure("网络连接失败"), networkFailure)

        val badFormat = OpdsClient(object : OpdsHttpTransport {
            override suspend fun get(url: String, username: String?, password: String?): OpdsHttpResult =
                OpdsHttpResult.Success(OpdsHttpResponse(200, "<html/>", null, url))

            override suspend fun getBytes(url: String, username: String?, password: String?): OpdsBytesResult =
                OpdsBytesResult.Failure("本用例用不到")

            override suspend fun post(
                url: String,
                username: String?,
                password: String?,
                body: String,
                contentType: String,
            ): OpdsHttpResult = OpdsHttpResult.Failure("本用例用不到 post")

            override suspend fun download(
                url: String,
                username: String?,
                password: String?,
                sink: okio.BufferedSink,
                onProgress: (Long, Long?) -> Unit,
            ): OpdsDownloadResult = error("本用例用不到 download")
        }).fetch("http://x/")
        assertTrue(badFormat is OpdsFetchResult.Failure)
        assertNotNull((badFormat as OpdsFetchResult.Failure).message)
    }

    @Test
    fun clientFetchLogoBytesFollowsFeedLogoAndFiltersBadResponses() = runBlocking {
        val xml = """
            <feed xmlns="http://www.w3.org/2005/Atom">
              <title>t</title>
              <logo>logo.png</logo>
            </feed>
        """.trimIndent()
        val image = byteArrayOf(1, 2, 3)
        fun clientWith(type: String?, bytes: ByteArray) = OpdsClient(object : OpdsHttpTransport {
            override suspend fun get(url: String, username: String?, password: String?): OpdsHttpResult =
                OpdsHttpResult.Success(OpdsHttpResponse(200, xml, "application/atom+xml", "http://x/opds/"))

            override suspend fun getBytes(url: String, username: String?, password: String?): OpdsBytesResult =
                OpdsBytesResult.Success(OpdsBytesResponse(200, bytes, type, url))

            override suspend fun post(
                url: String,
                username: String?,
                password: String?,
                body: String,
                contentType: String,
            ): OpdsHttpResult = OpdsHttpResult.Failure("本用例用不到 post")

            override suspend fun download(
                url: String,
                username: String?,
                password: String?,
                sink: okio.BufferedSink,
                onProgress: (Long, Long?) -> Unit,
            ): OpdsDownloadResult = error("本用例用不到 download")
        })
        assertArrayEquals(image, clientWith("image/png", image).fetchLogoBytes("http://x/opds"))
        // 非 image 类型、超上限都拒收。
        assertNull(clientWith("text/html", image).fetchLogoBytes("http://x/opds"))
        assertNull(clientWith("image/png", ByteArray(OpdsClient.MAX_LOGO_BYTES + 1)).fetchLogoBytes("http://x/opds"))
        // feed 没有 logo 时连字节都不请求。
        val noLogo = """
            <feed xmlns="http://www.w3.org/2005/Atom">
              <title>t</title>
            </feed>
        """.trimIndent()
        var asked = false
        val silent = OpdsClient(object : OpdsHttpTransport {
            override suspend fun get(url: String, username: String?, password: String?): OpdsHttpResult =
                OpdsHttpResult.Success(OpdsHttpResponse(200, noLogo, "application/atom+xml", "http://x/opds/"))

            override suspend fun getBytes(url: String, username: String?, password: String?): OpdsBytesResult {
                asked = true
                return OpdsBytesResult.Success(OpdsBytesResponse(200, image, "image/png", url))
            }

            override suspend fun post(
                url: String,
                username: String?,
                password: String?,
                body: String,
                contentType: String,
            ): OpdsHttpResult = OpdsHttpResult.Failure("本用例用不到 post")

            override suspend fun download(
                url: String,
                username: String?,
                password: String?,
                sink: okio.BufferedSink,
                onProgress: (Long, Long?) -> Unit,
            ): OpdsDownloadResult = error("本用例用不到 download")
        })
        assertNull(silent.fetchLogoBytes("http://x/opds"))
        assertTrue(!asked)
    }

    @Test
    fun feedNextHrefReadsRelNext() {
        val xml = """
            <feed xmlns="http://www.w3.org/2005/Atom">
              <title>书单</title>
              <link rel="self" href="/opds/new"/>
              <link rel="next" href="/opds/new?offset=60"/>
            </feed>
        """.trimIndent()
        assertEquals(
            "http://base/opds/new?offset=60",
            OpdsParser().parse(xml, "http://base/opds/").nextHref,
        )
        val noNext = """
            <feed xmlns="http://www.w3.org/2005/Atom">
              <title>书单</title>
            </feed>
        """.trimIndent()
        assertNull(OpdsParser().parse(noNext, "http://base/opds/").nextHref)
    }

    @Test
    fun feedBackRelsReadPreviousFirstUp() {
        // 真实形态（Calibre-Web 第二页）：previous/first/up 都带；根目录只有 self，三个都回 null。
        val xml = """
            <feed xmlns="http://www.w3.org/2005/Atom">
              <title>书单</title>
              <link rel="up" href="/opds"/>
              <link rel="first" href="/opds/category/7"/>
              <link rel="previous" href="/opds/category/7?offset=0"/>
            </feed>
        """.trimIndent()
        val feed = OpdsParser().parse(xml, "http://base/opds/category/7?offset=60")
        assertEquals("http://base/opds", feed.upHref)
        assertEquals("http://base/opds/category/7", feed.firstHref)
        assertEquals("http://base/opds/category/7?offset=0", feed.previousHref)
        val root = OpdsParser().parse(
            "<feed xmlns=\"http://www.w3.org/2005/Atom\"><title>t</title><link rel=\"self\" href=\"/opds\"/></feed>",
            "http://base/opds",
        )
        assertNull(root.upHref)
        assertNull(root.firstHref)
        assertNull(root.previousHref)
    }

    @Test
    fun percentEncodeKeepsUnreservedAndEncodesUtf8() {
        assertEquals("aZ0-._~", percentEncode("aZ0-._~"))
        // 已知向量：对真实 Calibre-Web 实测「茅盾」搜索用的就是这个编码，且取回了结果。
        assertEquals("%E8%8C%85%E7%9B%BE", percentEncode("茅盾"))
        assertEquals("%20", percentEncode(" "))
        // 路径段里的敏感字符也编：/ 与 ? 都不放行。
        assertEquals("a%2Fb%3Fc", percentEncode("a/b?c"))
        assertEquals("", percentEncode(""))
    }

    @Test
    fun searchUrlReplacesTemplateWithEncodedQuery() {
        // 真实形态：同一 feed 里既有带 {searchTerms} 占位符的搜索模板，又有指向 OSD 文档的 search 链接。
        val xml = """
            <feed xmlns="http://www.w3.org/2005/Atom">
              <title>书单</title>
              <link rel="search" type="application/atom+xml" href="/opds/search/{searchTerms}"/>
              <link rel="search" type="application/opensearchdescription+xml" href="/opds/osd"/>
            </feed>
        """.trimIndent()
        val feed = OpdsParser().parse(xml, "https://lib.example/opds/")
        // OSD 文档链接不含占位符，不当模板。
        assertEquals("https://lib.example/opds/search/{searchTerms}", feed.searchHref)
        assertEquals("https://lib.example/opds/search/%E8%8C%85%E7%9B%BE", feed.buildSearchUrl("茅盾"))
        assertEquals("https://lib.example/opds/search/a%20b", feed.buildSearchUrl("  a b  "))
        // 无模板（或空白词）返回 null，调用方据此隐藏入口/拒绝搜索。
        val noSearch = OpdsParser().parse(
            "<feed xmlns=\"http://www.w3.org/2005/Atom\"><title>t</title></feed>",
            "http://x/",
        )
        assertNull(noSearch.searchHref)
        assertNull(noSearch.buildSearchUrl("x"))
        assertNull(feed.buildSearchUrl("   "))
    }

    @Test
    fun clientFetchCoverBytesFiltersBadResponsesAndPassesCredentials() = runBlocking {
        val image = byteArrayOf(1, 2, 3)
        var seenUrl: String? = null
        var seenUser: String? = null
        var seenPass: String? = null
        fun clientWith(type: String?, bytes: ByteArray) = OpdsClient(object : OpdsHttpTransport {
            override suspend fun get(url: String, username: String?, password: String?): OpdsHttpResult =
                OpdsHttpResult.Failure("本用例用不到 get")

            override suspend fun getBytes(url: String, username: String?, password: String?): OpdsBytesResult {
                seenUrl = url
                seenUser = username
                seenPass = password
                return OpdsBytesResult.Success(OpdsBytesResponse(200, bytes, type, url))
            }

            override suspend fun post(
                url: String,
                username: String?,
                password: String?,
                body: String,
                contentType: String,
            ): OpdsHttpResult = OpdsHttpResult.Failure("本用例用不到 post")

            override suspend fun download(
                url: String,
                username: String?,
                password: String?,
                sink: okio.BufferedSink,
                onProgress: (Long, Long?) -> Unit,
            ): OpdsDownloadResult = error("本用例用不到 download")
        })
        assertArrayEquals(image, clientWith("image/jpeg", image).fetchCoverBytes("http://x/opds/cover/1", "alice", "pw"))
        assertEquals("http://x/opds/cover/1", seenUrl)
        assertEquals("alice", seenUser)
        assertEquals("pw", seenPass)
        // 非 image 类型拒收。
        assertNull(clientWith("text/html", image).fetchCoverBytes("http://x/opds/cover/1"))
        // 封面用放宽后的 8MB 上限：超过拒收；比 logo 的 2MB 上限大的图仍收。
        assertNull(clientWith("image/jpeg", ByteArray(OpdsClient.MAX_COVER_BYTES + 1)).fetchCoverBytes("http://x/opds/cover/1"))
        val betweenLimits = ByteArray(OpdsClient.MAX_LOGO_BYTES + 1)
        assertArrayEquals(betweenLimits, clientWith("image/jpeg", betweenLimits).fetchCoverBytes("http://x/opds/cover/1"))
    }
}
