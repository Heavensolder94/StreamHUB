package de.streamhub.tv
import org.junit.Test
import org.junit.Assert.*
class UnifiedPolicyTest {
    @Test fun normalizedSearch() { assertTrue(UnifiedPolicy.matches("Pokémon: Der Film","pokemon film"));assertFalse(UnifiedPolicy.matches("Pokémon","film"));assertTrue(UnifiedPolicy.matches("ÜBER","uber")) }
    @Test fun originValidation() { assertEquals("https://box.example:32400",UnifiedPolicy.plexOrigin("https://box.example:32400/"));listOf("http://box.example","https://u:p@box.example","https://box.example/path","https://box.example?token=1").forEach{assertNull(UnifiedPolicy.plexOrigin(it))} }
    @Test fun pathValidation() { assertEquals("/library/parts/123/file.mp4",UnifiedPolicy.plexPath("/library/parts/123/file.mp4","/library/parts/"));listOf("/library/parts/../foo","https://other.example/library/parts/1","/library/parts/%2e%2e/foo","/library/parts/1?token=1").forEach{assertNull(UnifiedPolicy.plexPath(it,"/library/parts/"))} }
    @Test fun boundedPageAndProgress() { assertEquals(24,UnifiedPolicy.pageSize(true));assertEquals(48,UnifiedPolicy.pageSize(false));assertEquals(0,UnifiedPolicy.progress(1,0));assertEquals(50,UnifiedPolicy.progress(10,20));assertEquals(100,UnifiedPolicy.progress(100,20)) }
}
