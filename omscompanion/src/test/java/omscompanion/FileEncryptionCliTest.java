package omscompanion;

import org.junit.*;
import org.junit.rules.TemporaryFolder;
import org.onemoresecret.protocol.OmsProtocol;

import javax.crypto.Cipher;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class FileEncryptionCliTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private static KeyPair keys;
    private Path directory, keyDirectory, input, keyFile;
    private final ByteArrayOutputStream stdout = new ByteArrayOutputStream(), stderr = new ByteArrayOutputStream();
    @BeforeClass public static void keys() throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA"); generator.initialize(2048); keys = generator.generateKeyPair();
    }
    @Before public void setup() throws Exception {
        directory = temp.newFolder("files with spaces").toPath(); keyDirectory = Files.createDirectory(directory.resolve("public"));
        keyFile = keyDirectory.resolve("Test key.x.509"); Files.write(keyFile, keys.getPublic().getEncoded());
        input = directory.resolve("source data.bin"); byte[] data = new byte[200000]; new Random(1).nextBytes(data); Files.write(input, data);
    }
    private int run(String... args) {
        stdout.reset(); stderr.reset();
        return FileEncryptionCli.run(args, keyDirectory, new PrintStream(stdout), new PrintStream(stderr));
    }
    private byte[] decrypt(Path file) throws Exception {
        try (var in = new DataInputStream(Files.newInputStream(file)); var plain = new ByteArrayOutputStream()) {
            var header = OmsProtocol.readHeader(in); byte[] aes = OmsProtocol.rsa(Cipher.DECRYPT_MODE, keys.getPrivate(), header.wrappedKey);
            try { OmsProtocol.decryptFile(header, aes, in, plain, null, null); return plain.toByteArray(); }
            finally { Arrays.fill(aes, (byte) 0); }
        }
    }
    @Test public void encryptsChunksByAliasAndRetainsInput() throws Exception {
        byte[] original = Files.readAllBytes(input);
        assertEquals(0, run("encrypt", "--key", "Test key", input.toString()));
        Path output = Path.of(input + ".oms"); assertArrayEquals(original, decrypt(output)); assertArrayEquals(original, Files.readAllBytes(input));
        assertTrue(OmsProtocol.hasMagic(Files.readAllBytes(output))); assertEquals(output.toString(), stdout.toString(StandardCharsets.UTF_8).strip());
        assertEquals("", stderr.toString());
    }
    @Test public void supportsExplicitKeyDirectoryFilenameAliasAndEmptyFile() throws Exception {
        Files.write(input, new byte[0]); Path output = directory.resolve("selected output.oms");
        assertEquals(0, FileEncryptionCli.run(new String[]{"encrypt", "--key", "Test key.x.509", "--key-dir", keyDirectory.toString(),
                "--output", output.toString(), "--", input.toString()}, directory.resolve("missing default"), new PrintStream(stdout), new PrintStream(stderr)));
        assertArrayEquals(new byte[0], decrypt(output));
    }
    @Test public void outputReplacementRequiresForceAndProtectsSourceAndKey() throws Exception {
        Path output = directory.resolve("existing.oms"); byte[] previous = {1, 2, 3}; Files.write(output, previous);
        assertEquals(1, run("encrypt", "--key", "Test key", "--output", output.toString(), input.toString()));
        assertArrayEquals(previous, Files.readAllBytes(output));
        assertEquals(0, run("encrypt", "--key", "Test key", "--force", "--output", output.toString(), input.toString()));
        assertArrayEquals(Files.readAllBytes(input), decrypt(output));
        byte[] source = Files.readAllBytes(input), publicKey = Files.readAllBytes(keyFile);
        for (Path destination : List.of(input, keyFile)) {
            assertEquals(1, run("encrypt", "--key", "Test key", "--force", "--output", destination.toString(), input.toString()));
        }
        assertArrayEquals(source, Files.readAllBytes(input)); assertArrayEquals(publicKey, Files.readAllBytes(keyFile));
        try (var files = Files.list(directory)) { assertFalse(files.anyMatch(path -> path.toString().endsWith(".part"))); }
    }
    @Test public void invalidArgumentsFailWithoutGuiOrFiles() throws Exception {
        for (String[] args : List.of(new String[]{}, new String[]{"unknown"}, new String[]{"encrypt"},
                new String[]{"encrypt", "--key"}, new String[]{"encrypt", "--key", "Test key", input.toString(), "extra"},
                new String[]{"encrypt", "--key", "../Test key", input.toString()},
                new String[]{"encrypt", "--key", "Test key", "--bogus", input.toString()},
                new String[]{"encrypt", "--key", "Test key", "--key", "Test key", input.toString()})) {
            assertEquals(Arrays.toString(args), 2, run(args)); assertTrue(stderr.toString().contains("Usage:"));
        }
        assertFalse(Files.exists(Path.of(input + ".oms")));
    }
    @Test public void missingOrInvalidFilesAndKeysLeaveExistingOutputUntouched() throws Exception {
        Path output = directory.resolve("preserve.oms"); byte[] original = {3, 2, 1}; Files.write(output, original);
        assertEquals(1, run("encrypt", "--key", "Absent", "--force", "--output", output.toString(), input.toString()));
        Files.writeString(keyFile, "not a public key");
        assertEquals(1, run("encrypt", "--key", "Test key", "--force", "--output", output.toString(), input.toString()));
        assertArrayEquals(original, Files.readAllBytes(output)); Files.write(keyFile, keys.getPublic().getEncoded());
        assertEquals(1, run("encrypt", "--key", "Test key", directory.toString()));
        assertEquals(1, run("encrypt", "--key", "Test key", "--output", directory.resolve("missing/output.oms").toString(), input.toString()));
        var weak = KeyPairGenerator.getInstance("RSA"); weak.initialize(1024); Files.write(keyFile, weak.generateKeyPair().getPublic().getEncoded());
        assertEquals(1, run("encrypt", "--key", "Test key", input.toString()));
        assertFalse(Files.exists(Path.of(input + ".oms")));
    }
    @Test public void helpReturnsSuccess() {
        assertEquals(0, run("--help")); assertTrue(stdout.toString().contains("--key <alias>")); assertEquals("", stderr.toString());
        assertEquals(0, run("encrypt", "--help"));
    }
    private Process startMain(Path cwd, String... args) throws Exception {
        Path java = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java");
        var command = new ArrayList<>(List.of(java.toString(), "-Djava.awt.headless=true", "-cp", System.getProperty("java.class.path"), Main.class.getName()));
        command.addAll(Arrays.asList(args));
        return new ProcessBuilder(command).directory(cwd.toFile()).redirectOutput(cwd.resolve("stdout.txt").toFile())
                .redirectError(cwd.resolve("stderr.txt").toFile()).start();
    }
    @Test public void mainRunsHeadlesslyWithoutPurgingDesktopStateOrStartingRemoteListener() throws Exception {
        Path working = Files.createDirectory(directory.resolve("tmp")); Files.writeString(working.resolve("keep.txt"), "desktop temp data");
        Path settings = directory.resolve("omscompanion.properties"); Files.writeString(settings, "sentinel=unchanged\n");
        Files.createDirectory(directory.resolve("remote-actions")); Files.writeString(directory.resolve("remote-actions/broken.json"), "would fail if remote actions were started");
        Process process = startMain(directory, "encrypt", "--key", "Test key", input.getFileName().toString());
        try {
            assertTrue("CLI failed to terminate", process.waitFor(15, TimeUnit.SECONDS));
            assertEquals(Files.readString(directory.resolve("stderr.txt")), 0, process.exitValue());
        } finally { if (process.isAlive()) process.destroyForcibly(); }
        assertArrayEquals(Files.readAllBytes(input), decrypt(Path.of(input + ".oms")));
        assertEquals("desktop temp data", Files.readString(working.resolve("keep.txt")));
        assertEquals("sentinel=unchanged\n", Files.readString(settings));
        assertFalse(Files.exists(directory.resolve("remote-actions/listener.lock")));
    }
    @Test public void mainHelpDoesNotCreateDesktopDirectoriesOrConfiguration() throws Exception {
        Path empty = temp.newFolder("help only").toPath(); Process process = startMain(empty, "--help");
        try { assertTrue(process.waitFor(15, TimeUnit.SECONDS)); assertEquals(0, process.exitValue()); }
        finally { if (process.isAlive()) process.destroyForcibly(); }
        assertFalse(Files.exists(empty.resolve("public"))); assertFalse(Files.exists(empty.resolve("tmp")));
        assertFalse(Files.exists(empty.resolve("omscompanion.properties"))); assertFalse(Files.exists(empty.resolve("remote-actions")));
    }
}
