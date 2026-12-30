package ai.opencode.feature.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceHtmlTests {
    private val host = "workspace-test.invalid"
    private val base = "https://$host/docs/index.html"

    @Test
    fun pathsAreCanonicalAndCannotEscapeTheRoot() {
        assertEquals("docs/app.css", WorkspaceHtmlPaths.normalize("docs/./assets/../app.css"))
        assertEquals("index.html", WorkspaceHtmlPaths.normalizeDocumentPath("/index.html"))
        for (path in listOf(
            "", "/etc/passwd", "../etc/passwd", "docs/../../etc/passwd", "docs\\app.css",
            "C:/Windows/win.ini", "docs//app.css", "docs/", "%2e%2e/etc/passwd",
        )) {
            assertNull(path, WorkspaceHtmlPaths.normalize(path))
        }
    }

    @Test
    fun onlyTheExactSyntheticOriginMapsToSourcePaths() {
        assertEquals(
            "docs/assets/my file.png",
            WorkspaceHtmlPaths.pathFromUrl("https://$host/docs/assets/my%20file.png", host),
        )
        assertEquals(
            "index.html",
            WorkspaceHtmlPaths.pathFromUrl("https://$host/docs/%2e%2e/index.html", host),
        )
        for (url in listOf(
            "https://evil.invalid/docs/app.css",
            "http://$host/docs/app.css",
            "https:///docs/app.css",
            "file:///etc/passwd",
            "content://media/external/images/1",
            "https://$host/../etc/passwd",
            "https://$host/docs/%2e%2e/%2e%2e/etc/passwd",
            "https://$host/docs/%2Fetc",
            "https://$host/docs/%252e%252e/etc",
            "https://$host/C:/Windows/win.ini",
            "https://$host/docs//app.css",
            "https://$host/docs/app.css%00",
        )) {
            assertNull(url, WorkspaceHtmlPaths.pathFromUrl(url, host))
        }
    }

    @Test
    fun relativeReferencesStayInsideTheDocumentSource() {
        assertEquals("docs/assets/app.css", WorkspaceHtmlPaths.resolveReference(base, "assets/app.css", host))
        assertEquals("index.html", WorkspaceHtmlPaths.resolveReference(base, "../index.html", host))
        assertEquals("docs/next.html", WorkspaceHtmlPaths.resolveReference(base, "next.html#top", host))
        for (reference in listOf(
            "https://evil.invalid/next.html", "//evil.invalid/next.html", "file:///etc/passwd",
            "javascript:location='https://evil.invalid'", "../../etc/passwd",
            "%2e%2e/%2e%2e/etc/passwd", "docs/%2e%2e/%2e%2e/%2e%2e/etc/passwd",
        )) {
            assertNull(reference, WorkspaceHtmlPaths.resolveReference(base, reference, host))
        }
    }

    @Test
    fun mainFrameNavigationStaysOnTheConfinedOrigin() {
        assertTrue(WorkspaceHtmlPaths.isConfinedNavigationUrl("https://$host/docs/next.html", host))
        assertTrue(WorkspaceHtmlPaths.isConfinedNavigationUrl("https://$host/docs/next.html#top", host))
        for (url in listOf(
            "https://evil.invalid/docs/next.html",
            "http://$host/docs/next.html",
            "file:///etc/passwd",
            "content://media/external/images/1",
            "https://$host/docs/%2e%2e/%2e%2e/etc/passwd",
        )) {
            assertFalse(url, WorkspaceHtmlPaths.isConfinedNavigationUrl(url, host))
        }
    }

    @Test
    fun mimeLookupAndCspCoverTheRequiredResourceTypes() {
        assertEquals("text/html", WorkspaceHtmlPaths.mimeType("index.html"))
        assertEquals("text/css", WorkspaceHtmlPaths.mimeType("assets/app.css"))
        assertEquals("text/javascript", WorkspaceHtmlPaths.mimeType("assets/app.js"))
        assertEquals("image/png", WorkspaceHtmlPaths.mimeType("assets/a.png"))
        assertEquals("font/woff2", WorkspaceHtmlPaths.mimeType("assets/a.woff2"))
        assertEquals("application/octet-stream", WorkspaceHtmlPaths.mimeType("assets/a.unknown"))

        val policy = WorkspaceHtmlCsp.POLICY
        assertTrue(policy.contains("script-src 'self' 'unsafe-inline'"))
        assertTrue(policy.contains("style-src 'self' 'unsafe-inline'"))
        assertTrue(policy.contains("img-src 'self' data:"))
        assertTrue(policy.contains("font-src 'self' data:"))
        assertTrue(policy.contains("media-src 'self' data:"))
        for (directive in listOf(
            "connect-src 'none'", "frame-src 'none'", "frame-ancestors 'none'", "object-src 'none'",
            "form-action 'none'", "base-uri 'none'",
        )) {
            assertTrue(directive, policy.contains(directive))
        }
        assertFalse(policy.contains("unsafe-eval"))

        val injected = WorkspaceHtmlCsp.inject("<!doctype html><html><head><script>run()</script></head></html>")
        assertTrue(injected.startsWith("<!doctype html>"))
        assertTrue(injected.indexOf("Content-Security-Policy") < injected.indexOf("<script"))
        val markupLikeText = WorkspaceHtmlCsp.inject("<html><!-- <head> --><script>run()</script></html>")
        assertTrue(markupLikeText.indexOf("Content-Security-Policy") < markupLikeText.indexOf("<script"))
        val quotedDoctype = WorkspaceHtmlCsp.inject("<!doctype html PUBLIC \"a>b\"><html><script>run()</script></html>")
        assertTrue(quotedDoctype.startsWith("<!doctype html PUBLIC \"a>b\"><meta"))
    }
}
