// SPDX-License-Identifier: Apache-2.0

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Holds a cluster member to one Aeron: {@code java CheckMemberAeron.java <member-aeron.sha256> <interfaces class>
 * <class path>}. The build runs it on the member's class path and on its shaded jar.
 *
 * <p>The number the member provides as {@code cluster-consensus} (no number is 1) names the consensus module classes
 * it must carry, by sha256: the version string is the same in both. A path that carries other ones, or two, fails.</p>
 */
public final class CheckMemberAeron {

    public static void main(final String[] args) throws Exception {
        if (args.length != 3) {
            System.err.println("usage: CheckMemberAeron <member-aeron.sha256> <interfaces class> <class path>");
            System.exit(64);
        }
        final List<Path> path = new ArrayList<>();
        for (final String element : args[2].split(File.pathSeparator)) {
            if (Files.exists(Path.of(element))) {
                path.add(Path.of(element));
            }
        }
        final int number = consensusNumber(path, args[1]);
        final Map<String, String> want = classes(Path.of(args[0]), number);
        if (want.isEmpty()) {
            fail("cluster-consensus is " + number + ", and " + args[0] + " names no classes for it");
        }
        int carriers = 0;
        for (final Path element : path) {
            carriers += check(element, number, want) ? 1 : 0;
        }
        if (carriers == 0) {
            fail("no Aeron consensus module on the path");
        }
        System.out.println("cluster-consensus " + number + ": the consensus module of its Aeron, and no other");
    }

    /** Whether the element carries the consensus module; ends the build when it carries another Aeron. */
    private static boolean check(final Path element, final int number, final Map<String, String> want) throws Exception {
        final Map<String, String> found = new TreeMap<>();
        boolean aeron = false;
        if (Files.isDirectory(element)) {
            for (final String name : want.keySet()) {
                if (Files.exists(element.resolve(name))) {
                    found.put(name, sha256(Files.readAllBytes(element.resolve(name))));
                }
            }
        } else {
            try (ZipFile jar = new ZipFile(element.toFile())) {
                aeron = jar.stream().anyMatch(e -> e.getName().startsWith("io/aeron/") && e.getName().endsWith(".class"));
                for (final String name : want.keySet()) {
                    final ZipEntry e = jar.getEntry(name);
                    if (e != null) {
                        try (InputStream in = jar.getInputStream(e)) {
                            found.put(name, sha256(in.readAllBytes()));
                        }
                    }
                }
            }
        }
        // number 1 is the official Aeron, which also comes in parts (aeron-client) without the consensus module
        if (found.isEmpty() && (!aeron || number == 1)) {
            return false;
        }
        if (!found.equals(want)) {
            fail("cluster-consensus is " + number + ", and " + element
                    + " carries an Aeron without the consensus module classes of that number: " + found);
        }
        return true;
    }

    private static int consensusNumber(final List<Path> path, final String interfaces) throws Exception {
        final URL[] urls = new URL[path.size()];
        for (int i = 0; i < urls.length; i++) {
            urls[i] = path.get(i).toUri().toURL();
        }
        try (URLClassLoader loader = new URLClassLoader(urls, ClassLoader.getPlatformClassLoader())) {
            final Map<?, ?> provides = (Map<?, ?>) loader.loadClass(interfaces).getMethod("provides").invoke(null);
            final Object number = provides.get("cluster-consensus");
            return number == null ? 1 : (Integer) number;
        }
    }

    /** Lines of {@code <number> <sha256> <class file>}; # starts a comment. */
    private static Map<String, String> classes(final Path pins, final int number) throws IOException {
        final Map<String, String> out = new TreeMap<>();
        for (final String line : Files.readAllLines(pins)) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            final String[] f = line.split(" +");
            if (f.length != 3) {
                fail(pins + ": not a line of <number> <sha256> <class file>: " + line);
            }
            if (Integer.parseInt(f[0]) == number) {
                out.put(f[2], f[1]);
            }
        }
        return out;
    }

    private static String sha256(final byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static void fail(final String message) {
        System.err.println("CheckMemberAeron: " + message);
        System.exit(1);
    }
}
