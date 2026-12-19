package com.morsen.ts3xclient.protocol;

import org.junit.Test;
import com.github.manevolent.ts3j.command.SingleCommand;
import com.github.manevolent.ts3j.command.MultiCommand;
import java.util.List;
import com.github.manevolent.ts3j.command.parameter.CommandParameter;
import com.github.manevolent.ts3j.command.parameter.CommandExactParameter;
import com.github.manevolent.ts3j.event.TS3Event;
import com.github.manevolent.ts3j.event.TS3Listener;
import com.github.manevolent.ts3j.event.UnknownTeamspeakEvent;
import com.github.manevolent.ts3j.protocol.ProtocolRole;
import java.util.Map;
import static org.junit.Assert.*;

public class TeamSpeakStreamsTest {
    @Test public void nativeSdpSurvivesTransportEscapingAndUnknownEventDispatch() {
        String offer = "v=0\r\ns=Phone / экран\r\na=msid:stream video\r\n";
        TeamSpeakStreams.Command response = TeamSpeakStreams.respond("opaque-id", 17, offer, true);
        CommandParameter[] params = response.parameters.entrySet().stream()
                .map(p -> new CommandExactParameter(p.getKey(), p.getValue())).toArray(CommandParameter[]::new);
        SingleCommand encoded = new SingleCommand(response.name, ProtocolRole.CLIENT, params);
        assertEquals(offer, SingleCommand.parse(ProtocolRole.CLIENT, encoded.build()).toMap().get("offer"));
        // TS3's bundled event API has no stream class: TS6 notifications must reach onUnknownEvent.
        TS3Event event = TS3Event.createEvent(SingleCommand.parse(ProtocolRole.SERVER,
                "notifystreamstarted id=opaque-id clid=17 name=Phone\\sscreen mode=1 audio=0"));
        final TeamSpeakStreams.Info[] seen = new TeamSpeakStreams.Info[1];
        event.fire(new TS3Listener() {
            @Override public void onUnknownEvent(UnknownTeamspeakEvent value) {
                assertEquals("notifystreamstarted", value.getCommand());
                seen[0] = TeamSpeakStreams.Info.parse(value.getMap());
            }
        });
        assertNotNull(seen[0]); assertEquals("Phone screen", seen[0].name);
    }
    @Test public void ts6ScreenSetupIncludesAllRequiredFields() {
        TeamSpeakStreams.Command setup = TeamSpeakStreams.setup("Phone screen");
        assertEquals("setupstream", setup.name);
        assertEquals(Map.of("name", "Phone screen", "type", "2", "bitrate", "1500",
                "accessibility", "1", "mode", "1", "viewer_limit", "4", "audio", "0"), setup.parameters);
    }
    @Test public void refusalStillSendsMandatoryEmptyOffer() {
        TeamSpeakStreams.Command refusal = TeamSpeakStreams.respond("stream-2", 17, "", false);
        assertTrue(refusal.parameters.containsKey("offer"));
        assertEquals("", refusal.parameters.get("offer"));
        assertEquals("0", refusal.parameters.get("decision"));
        assertEquals("1", TeamSpeakStreams.join("stream-2", 9, true).parameters.get("is_remove"));
    }
    @Test public void lateDiscoveryCannotResurrectStoppedStream() {
        TeamSpeakStreams.Directory directory = new TeamSpeakStreams.Directory();
        Map<String,String> event = Map.of("id", "a7e83", "clid", "9", "name", "Desktop", "mode", "1", "audio", "1");
        TeamSpeakStreams.Info stream = TeamSpeakStreams.Info.parse(event);
        assertNotNull(stream); assertTrue(stream.audio); assertEquals(9, stream.publisher);
        assertTrue(directory.put(stream));
        directory.stop(stream.id);
        assertFalse(directory.put(TeamSpeakStreams.Info.parse(event)));
        assertTrue(directory.snapshot().isEmpty());
        directory.clear(); // A new server session is a different namespace.
        assertTrue(directory.put(stream));
    }
    @Test public void absentOrMalformedStreamDoesNotCreateWatchButton() {
        assertNull(TeamSpeakStreams.Info.parse(Map.of("id", "", "clid", "9")));
        assertNull(TeamSpeakStreams.Info.parse(Map.of("id", "x", "clid", "0")));
        assertNull(TeamSpeakStreams.Info.parse(Map.of("id", "x", "clid", "70000")));
        assertNull(TeamSpeakStreams.Info.parse(Map.of("id", "x", "clid", "bad")));
    }
    @Test public void commandBudgetMeasuresEscapingAndUtf8RatherThanCharacterCount() {
        TeamSpeakStreams.signal("x", 1, "a".repeat(8800));
        assertThrows(IllegalArgumentException.class, () -> TeamSpeakStreams.signal("x", 1, " ".repeat(4800)));
        assertThrows(IllegalArgumentException.class, () -> TeamSpeakStreams.signal("x", 1, "я".repeat(4800)));
    }
    @Test public void publisherCanOnlyStopItsOwnStream() {
        TeamSpeakStreams.Info stream = new TeamSpeakStreams.Info("x", 9, "Screen", 1, false);
        assertEquals("stopstream", TeamSpeakStreams.stop(stream, 9).name);
        assertThrows(IllegalArgumentException.class, () -> TeamSpeakStreams.stop(stream, 17));
    }
    @Test public void supportComesFromServerCapabilityEvenWhenVersionIsOpaque() {
        ServerProtocolProfile profile = ServerProtocolProfile.unknown().mergeServerProperties(Map.of(
                "virtualserver_version", "opaque-build-hash", "virtualserver_capability_extensions", "S3,STREAM_P2P"));
        assertTrue(profile.getExtensions().contains("stream_p2p"));
        assertFalse(ServerProtocolProfile.unknown().mergeServerProperties(Map.of(
                "virtualserver_version", "3.13.7")).getExtensions().contains("stream_p2p"));
    }

    @Test public void viewerCountsComeFromStreamInfoNotViewerLimit() {
        List<SingleCommand> commands = MultiCommand.parse(ProtocolRole.SERVER,
                "notifystreaminfo id=one clid=9 viewer=2 viewer_limit=4|id=two clid=17 viewer=0").simplify();
        assertEquals(2, commands.size());
        assertEquals(2, TeamSpeakStreams.Info.parse(commands.get(0).toMap()).viewers);
        assertEquals(0, TeamSpeakStreams.Info.parse(commands.get(1).toMap()).viewers);
        for (String invalid : List.of("", "-2", "65536", "2147483648", "broken")) {
            TeamSpeakStreams.Info stream = TeamSpeakStreams.Info.parse(
                    Map.of("id", "s", "clid", "9", "viewer", invalid));
            assertNotNull(stream);
            assertEquals(TeamSpeakStreams.UNKNOWN_VIEWERS, stream.viewers);
        }
        assertEquals(TeamSpeakStreams.UNKNOWN_VIEWERS, TeamSpeakStreams.Info.parse(
                Map.of("id", "s", "clid", "9", "viewer_limit", "4")).viewers);
    }

    @Test public void newStreamsStartAtZeroButLateDiscoveryDoesNotInventACount() {
        TeamSpeakStreams.Directory directory = new TeamSpeakStreams.Directory();
        TeamSpeakStreams.Info stream = new TeamSpeakStreams.Info("s", 9, "Screen", 1, false);
        assertTrue(directory.put(stream, true));
        assertEquals(0, directory.snapshot().get("s").viewers);
        assertTrue(directory.viewerChanged("s", 17, true));
        assertTrue(directory.put(stream, true)); // Late duplicate start without a count.
        assertEquals(1, directory.snapshot().get("s").viewers);
        directory.clear();
        assertTrue(directory.put(stream));
        assertFalse(directory.viewerChanged("s", 17, true)); // Total is still unknown.
        assertEquals(TeamSpeakStreams.UNKNOWN_VIEWERS, directory.snapshot().get("s").viewers);
        assertTrue(directory.put(stream.withViewers(2)));
        assertEquals(2, directory.snapshot().get("s").viewers);
    }

    @Test public void notificationsAreDeduplicatedAndReconciledWithServerSnapshot() {
        TeamSpeakStreams.Directory directory = new TeamSpeakStreams.Directory();
        TeamSpeakStreams.Info stream = new TeamSpeakStreams.Info("s", 9, "Screen", 1, false, 2);
        directory.put(stream);
        assertTrue(directory.viewerChanged("s", 18, true));
        assertFalse(directory.viewerChanged("s", 18, true));
        assertEquals(3, directory.snapshot().get("s").viewers);
        assertTrue(directory.viewerChanged("s", 18, false));
        assertFalse(directory.viewerChanged("s", 18, false));
        assertTrue(directory.viewerChanged("s", 18, true)); // Rejoined.
        assertEquals(3, directory.snapshot().get("s").viewers);
        assertFalse(directory.viewerChanged("s", 9, true)); // Publisher isn't a viewer.
        assertFalse(directory.viewerChanged("s", 0, true));
        assertFalse(directory.viewerChanged("missing", 18, true));
        directory.put(stream.withViewers(1)); // A missed leave is corrected by the server.
        assertEquals(1, directory.snapshot().get("s").viewers);
        assertTrue(directory.viewerChanged("s", 18, false));
        assertFalse(directory.viewerChanged("s", 22, false)); // Can't go below zero.
        assertEquals(0, directory.snapshot().get("s").viewers);
        directory.stop("s");
        assertFalse(directory.viewerChanged("s", 18, true));
        assertFalse(directory.put(stream));
        assertTrue(directory.snapshot().isEmpty());
    }

    @Test public void streamStateEqualityUpdatesUiOnlyWhenValuesChange() {
        TeamSpeakStreams.Info first = new TeamSpeakStreams.Info("s", 9, "Screen", 1, false, 1);
        TeamSpeakStreams.Info duplicate = new TeamSpeakStreams.Info("s", 9, "Screen", 1, false, 1);
        assertEquals(first, duplicate);
        assertEquals(first.hashCode(), duplicate.hashCode());
        assertNotEquals(first, first.withViewers(2));
        assertSame(first, first.withViewers(1));
    }
}
