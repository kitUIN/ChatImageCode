package io.github.kituin.ChatImageCode;

import io.github.kituin.ChatImageCode.exception.InvalidChatImageCodeException;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ChatImageCodeTest {
    private static final String URL = "https://example.org:8443/a,b.png?token=a%2Bb==&size=3";

    @Test
    void preservesDisplayFieldsAndEncodedUrlAcrossWireAndJson() throws Exception {
        ChatImageCode code = new ChatImageCode.Builder().setName("名,字=&#44;]]").setPrefix(" [")
                .setSuffix("], ").setNsfw(true).setUrlForce(URL).build();
        String wire = code.toString();
        assertTrue(wire.contains(",pre= ["));
        assertTrue(wire.contains(",suf="));
        assertEquals(1, wire.split("nsfw=", -1).length - 1);

        ChatImageDescriptor decoded = ChatImageCode.parse(wire);
        assertEquals(code.getName(), decoded.getName());
        assertEquals(code.getPrefix(), decoded.getPrefix());
        assertEquals(code.getSuffix(), decoded.getSuffix());
        assertEquals(URL, decoded.getUrl());
        assertTrue(decoded.isNsfw());
        assertEquals(wire, decoded.toString());
        assertEquals(wire, ChatImageCode.fromJson(ChatImageCode.toJson(code)).toString());
    }

    @Test
    void acceptsLegacySyntaxWithoutConfusingFileUrlWithCacheKey() throws Exception {
        String url = new File("目录/has spaces.png").toURI().toASCIIString();
        ChatImageCode code = new ChatImageCode.Builder()
                .fromCode("[[CICode,prefix=(,suffix=),url=" + url + "]]").build();
        assertEquals("(", code.getPrefix());
        assertEquals(")", code.getSuffix());
        assertEquals(new File("目录/has spaces.png").getAbsolutePath(), code.getUrl());
        assertEquals(url, code.getOriginalUrl());
        assertEquals(url, ChatImageCode.toJson(code).getAsJsonObject().get("url").getAsString());
        assertEquals(url, ChatImageCode.parse(code.toString()).getUrl());
        assertEquals("file:///C:/My%20Pictures/demo.png",
                ChatImageCode.parse("[[CICode,url=file:///C:\\My Pictures\\demo.png]]").getUrl());
    }

    @Test
    void reusedBuilderDoesNotMutateExistingMessages() {
        ChatImageCode.Builder builder = new ChatImageCode.Builder().setName("one").setUrlForce(URL);
        ChatImageCode first = builder.build();
        ChatImageCode second = builder.setName("two").setUrlForce("https://example.org/b.png").build();
        assertNotSame(first, second);
        assertEquals("one", first.getName());
        assertEquals(URL, first.getUrl());
        assertEquals("two", second.getName());
        assertEquals("https://example.org/b.png", second.getUrl());
    }

    @Test
    void pureParsingAndIncompleteCodesNeverCallTheAdapter() throws Exception {
        IClientAdapter previous = ChatImageCodeInstance.CLIENT_ADAPTER;
        AtomicInteger calls = new AtomicInteger();
        ChatImageCodeInstance.CLIENT_ADAPTER = (IClientAdapter) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{IClientAdapter.class}, (proxy, method, args) -> {
                    calls.incrementAndGet();
                    throw new AssertionError("Unexpected adapter call: " + method.getName());
                });
        try {
            String tag = "[[CICode,url=https://example.org/ok.png]]";
            assertEquals("https://example.org/ok.png", ChatImageCode.parse(tag).getUrl());
            ChatImageCodeTool.parseMessage(tag + " [CQ:image,url=https://example.org/a.png] file:///a.png",
                    true, true, ignored -> {}, ignored -> {});
            ChatImageCode.fromJson(ChatImageCode.toJson(new ChatImageCode.Builder().setUrlForce(URL).build()));
            for (String invalid : new String[]{"url=https://example.org/a.png,broken", "name=image",
                    "url=file:///a.png,url=file:///b.png", "url=", "url=https://", "url=https://host:70000/a",
                    "url=ftp://example.org/a.png", "url=https://example.org/a.png,nsfw=maybe"}) {
                assertThrows(InvalidChatImageCodeException.class,
                        () -> new ChatImageCode.Builder().fromCode("[[CICode," + invalid + "]]"));
            }
            assertEquals(0, calls.get());
        } finally {
            ChatImageCodeInstance.CLIENT_ADAPTER = previous;
        }
    }

    @Test
    void hoverWaitsForConfirmationAndRequestsOncePerSession() {
        IClientAdapter previous = ChatImageCodeInstance.CLIENT_ADAPTER;
        AtomicInteger cacheChecks = new AtomicInteger();
        ChatImageCodeInstance.CLIENT_ADAPTER = (IClientAdapter) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{IClientAdapter.class}, (proxy, method, args) -> {
                    if ("checkCachePath".equals(method.getName())) {
                        cacheChecks.incrementAndGet();
                    } else {
                        throw new AssertionError("Unexpected call: " + method.getName());
                    }
                    return null;
                });
        try {
            ImageAccess.setLocalPolicy(file -> false);
            String url = new File("private image.png").toURI().toASCIIString();
            String text = "[[CICode,nsfw=true,url=" + url + "]]";
            ChatImageCode.Hover hover = new ChatImageCode.Hover();
            assertNull(hover.resolve("ordinary text"));
            assertNull(hover.resolve("[[CICode,name=bad]]"));
            ChatImageCode code = hover.resolve(text);
            assertNotNull(code);
            assertFalse(code.canPreview(false));
            assertFalse(code.load(false));

            ClientStorage.AddNsfw(code.getUrl(), 1);
            for (int frame = 0; frame < 30; frame++) {
                assertSame(code, hover.resolve(text));
                assertTrue(code.load(false));
            }

            ClientStorage.clear();
            assertFalse(code.load(false));
            assertTrue(code.load(true));

            hover.clear();
            assertNotSame(code, hover.resolve(text));
            assertEquals(2, cacheChecks.get());

            ChatImageCode attachment = hover.resolve("[[CICode,url=ci://0123456789abcdef0123456789abcdef.png]]");
            assertTrue(attachment.load(false));
            assertTrue(attachment.load(false));

            assertEquals(2, cacheChecks.get(), "Attachments should bypass the legacy file path");
        } finally {
            ImageAccess.resetLocalPolicy();
            ChatImageCodeInstance.CLIENT_ADAPTER = previous;
            ClientStorage.clear();
        }
    }
}
