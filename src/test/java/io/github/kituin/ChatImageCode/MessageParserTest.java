package io.github.kituin.ChatImageCode;

import io.github.kituin.ChatImageCode.exception.InvalidChatImageCodeException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MessageParserTest {
    private static final ParseOptions ALL = new ParseOptions(true, true);
    private static final String URL = "https://example.org/a.png";

    @Test
    void reportsOriginalUtf16RangesWithoutReencodingCqOrNormalizingBareText() {
        String cq = "[CQ:image,file=a,url=https://example.org/a&#44;b.png?x=1&amp;y=%2B]";
        String ci = "[[CICode,url=" + URL + ",name=A&#44;B,nsfw=true]]";
        String bare = "cdn.example.org/test.jpg";
        String text = "📷 " + cq + ci + " 📷 " + bare + "!";
        List<ImageMatch> matches = MessageParser.scan(text, ALL);
        assertEquals(3, matches.size());
        assertThrows(UnsupportedOperationException.class, matches::clear);
        assertEquals(3, matches.get(0).getStart());
        assertEquals(matches.get(0).getEnd(), matches.get(1).getStart());
        String[] tags = {cq, ci, bare};
        ImageMatch.Type[] types = {ImageMatch.Type.CQ, ImageMatch.Type.CICODE, ImageMatch.Type.URI};
        for (int i = 0; i < tags.length; i++) {
            ImageMatch match = matches.get(i);
            assertEquals(types[i], match.getType());
            assertEquals(tags[i], text.substring(match.getStart(), match.getEnd()));
        }
        assertEquals("https://example.org/a,b.png?x=1&y=%2B", matches.get(0).getDescriptor().getUrl());
        assertTrue(matches.get(1).getDescriptor().isNsfw());
        assertEquals("A,B", matches.get(1).getDescriptor().getName());
        assertEquals("https://" + bare, matches.get(2).getDescriptor().getUrl());
    }

    @Test
    void protectsDisabledAndInvalidTagBodiesFromBareUriScanning() {
        ParseOptions noCq = new ParseOptions(false, true);
        String outside = "https://example.org/outside.png";
        for (String region : Arrays.asList(
                "[CQ:image,url=" + URL + "]",
                "[CQ:image,file=" + URL + "]",
                "[[CICode,url=" + URL + ",broken]]",
                "[[CICode,url=" + URL + ",nsfw=invalid]]",
                "[[CICode,url=" + URL + ",nsfw=true",
                "[CQ:image,url=" + URL)) {
            String text = outside + region;
            List<ImageMatch> matches = MessageParser.scan(text, noCq);
            assertEquals(1, matches.size(), text);
            assertEquals(outside, matches.get(0).getDescriptor().getUrl());
            List<String> parts = new ArrayList<>();
            ChatImageCodeTool.parseMessage(text, false, true, parts::add, image -> parts.add(image.getUrl()));
            assertEquals(Arrays.asList(outside, region), parts);
        }
        String bad = "[CQ:image,file=" + URL + "]";
        List<ImageMatch> after = MessageParser.scan(bad + outside, ALL);
        assertEquals(1, after.size());
        assertEquals(bad.length(), after.get(0).getStart());
    }

    @Test
    void onlyExplicitTagDeterminesTheImageAndItsSensitiveFlag() {
        String name = "[CQ:image,url=https://example.org/other.png]";
        String ci = new ChatImageCode.Builder().setName(name).setUrlForce(URL).setNsfw(true).build().toString();
        List<ImageMatch> images = MessageParser.scan(ci, ALL);
        assertEquals(1, images.size());
        assertTrue(images.get(0).getDescriptor().isNsfw());
        assertEquals(name, images.get(0).getDescriptor().getName());
        String malformed = "[[CICode,name=" + name + ",url=" + URL + ",nsfw=true]]";
        assertTrue(MessageParser.scan(malformed, ALL).isEmpty());
        assertEquals(malformed, ChatImageCodeTool.checkCQCode(malformed));
    }

    @Test
    void onlyExactSingleCicodeReplacesATextTooltip() throws Exception {
        String code = "[[CICode,url=" + URL + ",name=Photo]]";
        ChatImageCode.Hover hover = new ChatImageCode.Hover();
        assertEquals(URL, ChatImageCode.parse("prefix " + code).getUrl());
        assertEquals(URL, ChatImageCode.parseExact(code).getUrl());
        assertEquals(URL, hover.resolve(code).getUrl());
        for (String text : Arrays.asList(null, "example " + code, code + " more", code + code,
                code + "[[CICode,name=other]]", code + "\n", "[[CICode,name=bad]]")) {
            assertThrows(InvalidChatImageCodeException.class, () -> ChatImageCode.parseExact(text));
            assertNull(hover.resolve(text));
        }
    }

    @Test
    void quickFilterDistinguishesOrdinaryTextAndOptionalSyntaxes() {
        ParseOptions explicit = new ParseOptions(false, false);
        String cq = "[CQ:image,url=https://localhost/upload]";
        assertFalse(MessageParser.mayContainImage("version 1.20.1", ALL));
        assertFalse(MessageParser.mayContainImage(URL, explicit));
        assertFalse(MessageParser.mayContainImage(cq, explicit));
        assertTrue(MessageParser.mayContainImage(cq, ALL));
        assertTrue(MessageParser.mayContainImage("[[CICode,url=https://localhost/upload]]", explicit));
    }

    @Test
    void legacyTwoStepParsingReportsInvalidCicodeAndKeepsItsText() {
        String invalid = "[[CICode,url=" + URL + ",broken]]";
        ChatImageBoolean plain = new ChatImageBoolean(false);
        List<Exception> errors = new ArrayList<>();
        List<Object> parts = ChatImageCodeTool.sliceMsg(invalid, false, plain, errors::add);
        assertEquals(1, errors.size());
        assertTrue(plain.isValue());
        assertSame(parts, ChatImageCodeTool.checkImageUri(parts, false, plain));
        assertTrue(plain.isValue());
        assertEquals(Arrays.asList(invalid), parts);
    }

    @Test
    void convertsMultipleCqTagsWithDifferentLengthsAndSignedUrls() {
        String input = "a[CQ:image,file=long-filename,url=https://a.org/1.png?sig=a==&amp;k=%2B]"
                + "b[CQ:image,url=]c[CQ:image,url=https://b.org/2.png?x=$1]d";
        String expected = "a[[CICode,url=https://a.org/1.png?sig=a==&k=%2B]]"
                + "b[CQ:image,url=]c[[CICode,url=https://b.org/2.png?x=$1]]d";
        assertEquals(expected, ChatImageCodeTool.checkCQCode(input));
        assertEquals("[CQ:image,url]", ChatImageCodeTool.checkCQCode("[CQ:image,url]"));
        assertEquals("[CQ:image,file=x]", ChatImageCodeTool.checkCQCode("[CQ:image,file=x]"));
    }

    @Test
    void emitsTextAndUrlsInOrderWithoutDroppingEncodedParameters() {
        String ipv6 = "https://[::1]:8443/a.PNG?q=pic%2Fone&v=2+3#view";
        String http = "http://127.0.0.1:8080/api/demo.gif?sig=a%2Bb==";
        String file = "file:///C:/My%20Images/chart.jpeg";
        String message = "see " + ipv6 + " " + http + " " + file + " end";
        List<String> parts = new ArrayList<>();
        ChatImageCodeTool.parseMessage(message, true, true, parts::add, image -> parts.add(image.getUrl()));
        assertEquals(Arrays.asList("see ", ipv6, " ", http, " ", file, " end"), parts);
    }

    @Test
    void preservesMalformedCodesAndSurroundingText() {
        String malformed = "[[CICode,url=https://example.org/a.png,broken]]";
        String valid = "[[CICode,url=https://example.org/b.png]]";
        String message = "a" + malformed + "b" + valid + valid + "c";
        List<String> parts = new ArrayList<>();
        ChatImageCodeTool.parseMessage(message, true, true, parts::add, image -> parts.add(image.getUrl()));
        assertEquals(Arrays.asList("a" + malformed + "b", "https://example.org/b.png",
                "https://example.org/b.png", "c"), parts);
    }

    @Test
    void legacyApiExpandsInPlaceAndKeepsAdjacentImages() {
        ChatImageBoolean allString = new ChatImageBoolean(true);
        String image = "[[CICode,url=https://example.org/1.png]]";
        List<Object> parts = ChatImageCodeTool.sliceMsg(image + image + " https://example.org/2.png end",
                true, allString, error -> fail(error));
        assertFalse(allString.isValue());
        assertEquals(3, parts.size());
        assertSame(parts, ChatImageCodeTool.checkImageUri(parts, true, allString));
        assertEquals(5, parts.size());
        assertEquals(" ", parts.get(2));
        assertEquals("https://example.org/2.png", ((ChatImageCode) parts.get(3)).getUrl());
        assertTrue(((ChatImageCode) parts.get(3)).isSendFromSelf());
        assertEquals(" end", parts.get(4));
    }

    @Test
    void honorsFeatureFlagsAndIgnoresOrdinaryFileNames() {
        String text = "photo.png [CQ:image,url=https://example.org/demo.png] https://example.org/a.png";
        List<String> parts = new ArrayList<>();
        ChatImageCodeTool.parseMessage(text, false, false, parts::add, image -> fail("Unexpected image"));
        assertEquals(Arrays.asList(text), parts);
        parts.clear();
        ChatImageCodeTool.parseMessage("photo.png cdn.example.org/dir/a.jpg", false, true,
                parts::add, image -> parts.add(image.getUrl()));
        assertEquals(Arrays.asList("photo.png ", "https://cdn.example.org/dir/a.jpg"), parts);
    }

    @Test
    void attachmentIdentifiersWorkInChatAndCicode() throws Exception {
        String base = "ci://0123456789abcdef0123456789abcdef.";
        for (String extension : Arrays.asList("jpg", "jpeg", "png", "bmp", "gif", "ico", "webp", "jfif")) {
            String url = base + extension;
            ChatImageCode code = ChatImageCode.lazy("[[CICode,url=" + url + "]]");
            assertEquals(url, code.getUrl());
            List<String> parts = new ArrayList<>();
            ChatImageCodeTool.parseMessage("a " + url + " b", false, true,
                    parts::add, image -> parts.add(image.getUrl()));
            assertEquals(Arrays.asList("a ", url, " b"), parts);
        }
        String invalid = base + "bin ci://1234.png " + base + "png/other";
        List<String> text = new ArrayList<>();
        ChatImageCodeTool.parseMessage(invalid, false, true, text::add, image -> fail("Invalid attachment"));
        assertEquals(Arrays.asList(invalid), text);
    }
}
