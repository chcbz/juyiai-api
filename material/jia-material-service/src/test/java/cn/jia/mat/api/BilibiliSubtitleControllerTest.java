package cn.jia.mat.api;
import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;
import java.net.URI;
class BilibiliSubtitleControllerTest {
 @Test void rejectsUrlsAndInvalidPartsWithoutNetwork(){var c=new BilibiliSubtitleController();assertEquals(400,c.get("https://example.org",1).getStatusCode().value());assertEquals(400,c.get("BV1xx411c7mD",0).getStatusCode().value());}
 @Test void onlyKnownSubtitleOrigins(){assertTrue(BilibiliSubtitleController.track(URI.create("https://aisubtitle.hdslb.com/bfs/ai_subtitle/file")));for(var uri:new String[]{"https://example.org/bfs/a","https://i0.hdslb.com@localhost/bfs/a","http://i0.hdslb.com/bfs/a","https://i0.hdslb.com:123/bfs/a","https://i0.hdslb.com/foo"})assertFalse(BilibiliSubtitleController.track(URI.create(uri)));}
}
