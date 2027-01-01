package io.github.kituin.ChatImageCode;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ImageCommandTest {
    @Test void parsedArgumentsMatchThePreviousLoaderBuilder() {
        String[] urls = {"https://example.org/map,1.png?sig=abc%2B+&k=v",
                "ci://00112233445546778899aabbccddeeff.gif", "file:///private.png",
                "ci-draft://00112233445566778899aabbcc.png", "C:\\private\\map.png"};
        String[] names = {null, "", "Map, \"alpha\"", "地图]]&#44;", "file:///private.png"};
        for (String url : urls) {
            for (String name : names) {
                String previous = ChatImageCodeInstance.createBuilder().setUrlForce(url).setName(name).build().toString();
                assertEquals(ImageAccess.containsLocalUri(previous) ? "" : previous, ImageAccess.imageCommand(url, name));
            }
        }
    }

    @Test void explicitAndFallbackDispatchersEncodeIdenticalArguments() {
        String url = "https://example.org/a,b.png";
        assertEquals(ImageAccess.imageCommand(url, null), ImageAccess.expandImageCommand("/chatimage url " + url));
        assertEquals(ImageAccess.imageCommand(url, "Map, \"alpha\""),
                ImageAccess.expandImageCommand("/chatimage send \"Map, \\\"alpha\\\"\" " + url));
    }

    @Test void invalidUrlsAreRejectedByBothDispatchers() {
        for (String url : new String[]{"oops", "http://", "https://host:70000/file", "ftp://example.org/map.png",
                "ci://not-an-id.png", "file:///private.png", "https://example.org/invalid%xx.png"}) {
            assertEquals("", ImageAccess.imageCommand(url, null));
            assertEquals("", ImageAccess.imageCommand(url, "Map"));
            assertEquals("", ImageAccess.expandImageCommand("/chatimage url " + url));
            assertEquals("", ImageAccess.expandImageCommand("/chatimage send Map " + url));
        }
        assertEquals("", ImageAccess.imageCommand(null, null));
        assertEquals("", ImageAccess.imageCommand("  ", null));
    }
}
