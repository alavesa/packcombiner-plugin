package fi.alavesa.packcombiner.delivery;

import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The filter works on Minecraft's packet classes by NAME (no compile-time dependency on the server), so the tests stand in
 * fake classes shaped like the real ones: a record with id()/url(), a record with Optional id(), and a bundle with
 * subPackets() and an Iterable constructor. Paper's Player#sendResourcePacks puts the pack packets INSIDE a bundle (verified
 * against paper-26.3.jar and on a real 26.3 client), so the bundle cases are the ones that matter.
 */
class PushFilterTest {
    public record Push(UUID id, String url) { }
    public record Pop(Optional<UUID> id) { }
    public record Other(String name) { }
    public static final class Bundle {
        private final Iterable<Object> packets;
        public Bundle(Iterable<Object> packets) { this.packets = packets; }
        public Iterable<Object> subPackets() { return packets; }
    }

    static final UUID OWN = UUID.nameUUIDFromBytes("own".getBytes()), THEIRS = UUID.nameUUIDFromBytes("theirs".getBytes());
    private String savedPush, savedPop, savedBundle;
    private final List<String> held = new ArrayList<>();

    @BeforeEach void fakeNames() {
        savedPush = PushFilter.PUSH; savedPop = PushFilter.POP; savedBundle = PushFilter.BUNDLE;
        PushFilter.PUSH = Push.class.getName(); PushFilter.POP = Pop.class.getName(); PushFilter.BUNDLE = Bundle.class.getName();
        held.clear();
    }
    @AfterEach void restore() { PushFilter.PUSH = savedPush; PushFilter.POP = savedPop; PushFilter.BUNDLE = savedBundle; }

    private EmbeddedChannel channel(String... allow) {
        return new EmbeddedChannel(PushFilter.forTest(OWN, a -> List.of(allow).stream().anyMatch(x -> a[0].equalsIgnoreCase(x) || a[1].contains(x)), (id, url) -> held.add(id + " " + url)));
    }

    @Test void aBundledPushOfAnotherPluginIsDroppedAndTheRestOfTheBundleSurvives() {
        EmbeddedChannel ch = channel();
        ch.writeOutbound(new Bundle(List.of(new Push(THEIRS, "http://x/a.zip"), new Other("keep"), new Push(OWN, "http://x/own.zip"))));
        Bundle out = ch.readOutbound();
        List<Object> inner = new ArrayList<>();
        out.subPackets().forEach(inner::add);
        assertEquals(List.of(new Other("keep"), new Push(OWN, "http://x/own.zip")), inner);
        assertEquals(List.of(THEIRS + " http://x/a.zip"), held);
    }

    @Test void aBundleThatOnlyHoldsAnotherPluginsPackIsDroppedWhole() {
        EmbeddedChannel ch = channel();
        ch.writeOutbound(new Bundle(List.of(new Pop(Optional.empty()), new Push(THEIRS, "http://x/a.zip"))));
        assertNull(ch.readOutbound(), "nothing may reach the client");
        assertEquals(1, held.size());
    }

    @Test void aPlainPushOfAnotherPluginIsDropped() {
        EmbeddedChannel ch = channel();
        ch.writeOutbound(new Push(THEIRS, "http://x/a.zip"));
        assertNull(ch.readOutbound());
        assertEquals(1, held.size());
    }

    @Test void ourOwnPackAndUnrelatedPacketsPass() {
        EmbeddedChannel ch = channel();
        ch.writeOutbound(new Push(OWN, "http://x/own.zip"), new Other("chat"));
        assertEquals(new Push(OWN, "http://x/own.zip"), ch.readOutbound());
        assertEquals(new Other("chat"), ch.readOutbound());
        assertTrue(held.isEmpty());
    }

    @Test void removeEveryPackIsHeldBackButRemovingOurOwnIsNot() {
        EmbeddedChannel ch = channel();
        ch.writeOutbound(new Pop(Optional.empty()), new Pop(Optional.of(THEIRS)), new Pop(Optional.of(OWN)));
        assertEquals(new Pop(Optional.of(OWN)), ch.readOutbound());
        assertNull(ch.readOutbound());
    }

    @Test void allowThroughByUrlFragmentOrIdLetsAPackPass() {
        EmbeddedChannel ch = channel("cdn.example.com");
        ch.writeOutbound(new Bundle(List.of(new Push(THEIRS, "https://cdn.example.com/third-party.zip"))));
        assertNotNull(ch.readOutbound());
        assertTrue(held.isEmpty());
        EmbeddedChannel byId = channel(THEIRS.toString());
        byId.writeOutbound(new Push(THEIRS, "http://x/a.zip"));
        assertNotNull(byId.readOutbound());
    }
}
