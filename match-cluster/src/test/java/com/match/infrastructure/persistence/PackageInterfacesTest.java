// SPDX-License-Identifier: Apache-2.0
package com.match.infrastructure.persistence;

import com.match.MatchSettingNames;
import com.match.application.engine.EngineConfigStateMachine;
import com.openexchange.cluster.UnknownSettings;
import org.junit.Test;
import org.w3c.dom.Element;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The package manifest states what the code runs with: {@code provides} and {@code settings} as
 * {@link PackageInterfaces} prints them, {@code requires} from {@code interfaces.json} at the repository root. Each is
 * held here to the constant it stands for, so a schema, behaviour, format, kit or Aeron change that is not carried into
 * the manifest fails the build.
 */
public class PackageInterfacesTest {

    private static final Path REPO = Path.of("..");

    private static int schemaVersion(final String file) throws Exception {
        final DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        final Element root = f.newDocumentBuilder()
                .parse(REPO.resolve("match-common/src/main/resources/sbe").resolve(file).toFile()).getDocumentElement();
        return Integer.parseInt(root.getAttribute("version"));
    }

    private static Object kitChallengeVersion() throws Exception {
        final Field f = Class.forName("com.openexchange.cluster.auth.SessionChallenge").getDeclaredField("VERSION");
        f.setAccessible(true);
        return f.get(null);
    }

    /** The first eight bytes of the kit's challenge for one kind of session. */
    private static String kitChallengeDomain(final String name) throws Exception {
        final Class<?> domain = Class.forName("com.openexchange.cluster.auth.SessionChallenge$Domain");
        for (final Object d : domain.getEnumConstants()) {
            if (((Enum<?>) d).name().equals(name)) {
                final Field f = domain.getDeclaredField("bytes");
                f.setAccessible(true);
                return new String((byte[]) f.get(d), StandardCharsets.US_ASCII);
            }
        }
        throw new AssertionError("the kit has no challenge domain " + name);
    }

    @Test
    public void providesAreTheCodeConstants() throws Exception {
        final Map<String, Integer> want = new TreeMap<>();
        want.put("order-wire", com.match.infrastructure.generated.MessageHeaderDecoder.SCHEMA_VERSION);
        want.put("me-journal", com.match.infrastructure.mejournal.generated.MessageHeaderEncoder.SCHEMA_VERSION);
        want.put("match-behaviour", 64 - Long.numberOfLeadingZeros(com.match.application.engine.BehaviorVersions.PRODUCTION.mask()));
        want.put("config-status", Integer.parseInt(ConfigStatusWriter.FORMAT.substring("oe-config-status/".length())));
        want.put("cluster-auth", PackageInterfaces.CLUSTER_AUTH);
        want.put("aeron-protocol", PackageInterfaces.AERON_PROTOCOL);
        want.put("cluster-consensus", PackageInterfaces.CLUSTER_CONSENSUS);
        want.put("engine-http", PackageInterfaces.ENGINE_HTTP);
        want.put("nonzero-fill-quote", PackageInterfaces.NONZERO_FILL_QUOTE);
        want.put("market-worst-price-bound", 1);
        want.put("client-session-limit", 1);
        assertEquals(want, PackageInterfaces.provides());
        // the schema files the codecs are generated from say the same
        assertEquals(schemaVersion("order-schema.xml"), (int) want.get("order-wire"));
        assertEquals(schemaVersion("me-journal-schema.xml"), (int) want.get("me-journal"));
    }

    @Test
    public void clusterAuthIsTheChallengeVersionOfTheKitThisJarCarries() throws Exception {
        final int v = PackageInterfaces.CLUSTER_AUTH;
        assertEquals("the kit's challenge version moved: raise CLUSTER_AUTH with it", (byte) v, kitChallengeVersion());
        assertEquals("OE-AUTH" + v, kitChallengeDomain("SESSION"));
        assertEquals("OE-ARCH" + v, kitChallengeDomain("ARCHIVE"));
        assertEquals("OE-BKUP" + v, kitChallengeDomain("BACKUP"));
    }

    @Test
    public void aeronProtocolWasDeclaredForTheAeronThisJarCarries() {
        assertEquals("Aeron moved: decide whether its cluster or archive wire changed, raise AERON_PROTOCOL if it did,"
                + " then update this pin", "1.54.3", io.aeron.AeronVersion.VERSION);
        assertEquals(1, PackageInterfaces.AERON_PROTOCOL);
    }

    /**
     * cluster-consensus is told by the consensus module classes on the class path: the version string is 1.54.3 with the
     * official Aeron too.
     */
    @Test
    public void clusterConsensusNamesTheConsensusModuleThisJarCarries() throws Exception {
        assertEquals(2, PackageInterfaces.CLUSTER_CONSENSUS);
        int classes = 0;
        for (final String line : Files.readAllLines(REPO.resolve(".github/scripts/member-aeron.sha256"))) {
            final String[] f = line.split(" ");
            if (f[0].equals("2")) {
                try (InputStream in = io.aeron.AeronVersion.class.getResourceAsStream("/" + f[2])) {
                    assertEquals(f[2], f[1], HexFormat.of().formatHex(
                            MessageDigest.getInstance("SHA-256").digest(in.readAllBytes())));
                }
                classes++;
            }
        }
        assertEquals(5, classes);
    }

    /** interfaces.json, whitespace ignored: exactly {"requires":{"<name>":[min,max],...}} with names ascending. */
    private static Map<String, int[]> requires() throws Exception {
        final String text = Files.readString(REPO.resolve("interfaces.json")).replaceAll("\\s", "");
        final Matcher whole = Pattern.compile("\\{\"requires\":\\{(.*)\\}\\}").matcher(text);
        assertTrue("interfaces.json holds exactly a requires object: " + text, whole.matches());
        final Map<String, int[]> out = new TreeMap<>();
        final List<String> order = new ArrayList<>();
        final Matcher e = Pattern.compile("\"([a-z-]+)\":\\[(\\d+),(\\d+)\\](,|$)").matcher(whole.group(1));
        int end = 0;
        while (e.find() && e.start() == end) {
            out.put(e.group(1), new int[] {Integer.parseInt(e.group(2)), Integer.parseInt(e.group(3))});
            order.add(e.group(1));
            end = e.end();
        }
        assertEquals("interfaces.json requires is not a list of \"name\": [min, max]: " + text, whole.group(1).length(), end);
        assertEquals("names ascending", new ArrayList<>(out.keySet()), order);
        return out;
    }

    @Test
    public void interfacesJsonRangesAreTheDecodersFloorAndCeiling() throws Exception {
        final Map<String, int[]> r = requires();
        assertEquals(List.of("aeron-protocol", "market-worst-price-sent", "match-behaviour", "order-wire"), new ArrayList<>(r.keySet()));
        // match-behaviour: the behaviour versions this jar can replay, a contiguous range from the recorded floor
        final int[] behaviours = MatchMemberCompat.behaviors();
        final int lo = behaviours[0];
        final int hi = behaviours[behaviours.length - 1];
        assertEquals("the supported behaviours are not one contiguous range", hi - lo + 1, behaviours.length);
        assertEquals(com.match.application.engine.EngineConfigState.MIN_BEHAVIOR_VERSION, lo);
        assertArrayEquals(new int[] {lo, hi}, r.get("match-behaviour"));
        // order-wire: the ingress gate's range, the same the member compat states
        assertArrayEquals(new int[] {SbeDemuxer.MIN_SUPPORTED_SCHEMA_VERSION,
                com.match.application.engine.BehaviorVersions.PRODUCTION.maxOrderWire()}, r.get("order-wire"));
        assertArrayEquals(new int[] {MatchMemberCompat.WIRE_FLOOR, MatchMemberCompat.WIRE_TOP}, r.get("order-wire"));
        // aeron-protocol: a member speaks exactly the wire of the Aeron it carries
        assertArrayEquals(new int[] {PackageInterfaces.AERON_PROTOCOL, PackageInterfaces.AERON_PROTOCOL},
                r.get("aeron-protocol"));
        // the core must send the worst price this engine refuses a market order without
        assertArrayEquals(new int[] {1, 1}, r.get("market-worst-price-sent"));
    }

    @Test
    public void settingsAreTheEnvironmentNamesTheMemberAccepts() {
        final List<String> settings = PackageInterfaces.settings();
        assertEquals(List.of("MATCH_MAX_CLIENT_SESSIONS", "ME_AUTH_CREDENTIAL", "ME_AUTH_KEYS"), settings);
        // the member starts with every listed name set ...
        assertNull(UnknownSettings.refusal("match-cluster.jar", MatchSettingNames.ENV_PREFIXES,
                MatchSettingNames.PROPERTY_PREFIXES, MatchSettingNames.accepted(), settings, List.of()));
        for (final String name : settings) {
            assertNull(name, ClusterConfig.removedSettingsRefusal(n -> n.equals(name) ? "" : null));
        }
        // ... and every accepted environment name left out is one it refuses when set
        for (final String name : MatchSettingNames.accepted()) {
            if (MatchSettingNames.ENV_PREFIXES.stream().anyMatch(name::startsWith) && !settings.contains(name)) {
                assertNotNull(name, ClusterConfig.removedSettingsRefusal(n -> n.equals(name) ? "" : null));
            }
        }
    }

    @Test
    public void mainPrintsProvidesAndSettings() {
        final PrintStream out = System.out;
        final ByteArrayOutputStream buf = new ByteArrayOutputStream();
        System.setOut(new PrintStream(buf, true, StandardCharsets.UTF_8));
        try {
            PackageInterfaces.main(new String[0]);
        } finally {
            System.setOut(out);
        }
        assertEquals("{\"provides\":{\"aeron-protocol\":1,\"client-session-limit\":1,\"cluster-auth\":2,\"cluster-consensus\":2,\"config-status\":1,\"engine-http\":1,"
                + "\"market-worst-price-bound\":1,\"match-behaviour\":3,\"me-journal\":3,\"nonzero-fill-quote\":1,\"order-wire\":15},"
                + "\"settings\":[\"MATCH_MAX_CLIENT_SESSIONS\",\"ME_AUTH_CREDENTIAL\",\"ME_AUTH_KEYS\"]}\n",
                buf.toString(StandardCharsets.UTF_8).replace(System.lineSeparator(), "\n"));
    }
}
