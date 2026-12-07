package omscompanion;

import omscompanion.crypto.RSAUtils;
import org.onemoresecret.protocol.OmsProtocol;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.*;
import java.security.interfaces.RSAPublicKey;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/** One-shot encryption without GUI, clipboard, configuration writes, or Nostr connections. */
public final class FileEncryptionCli {
    private FileEncryptionCli() {}
    private static final String HELP = """
            Usage:
              java -jar omscompanion.jar encrypt --key <alias> [options] <file>
              java -jar omscompanion.jar --help

            Options:
              --key <alias>       Imported public-key alias, with or without .x.509
              --key-dir <folder>  Public-key directory (default: ./public)
              --output <file>     Destination (default: <file>.oms)
              --force             Replace an existing destination
              --                  Treat remaining arguments as filenames
              --help              Show this help

            Uses OMS v1 encrypted-file format. The source is retained.
            Exit codes: 0 success/help, 1 encryption or file error, 2 invalid arguments.
            With no arguments, starts the desktop application.
            """;

    public static int run(String[] args, Path defaultKeyDirectory, PrintStream out, PrintStream err) {
        try {
            if (args.length == 1 && (args[0].equals("--help") || args[0].equals("help"))) { out.print(HELP); return 0; }
            if (args.length == 0 || !args[0].equals("encrypt")) throw new IllegalArgumentException("Expected the encrypt command.");
            String alias = null, source = null, destination = null;
            Path keyDirectory = defaultKeyDirectory;
            boolean force = false, filenames = false;
            Set<String> seen = new HashSet<>();
            for (int i = 1; i < args.length; i++) {
                String arg = args[i];
                if (!filenames && arg.equals("--help")) { out.print(HELP); return 0; }
                if (!filenames && arg.equals("--")) { filenames = true; continue; }
                if (!filenames && arg.startsWith("-")) {
                    if (!Set.of("--key", "--key-dir", "--output", "--force").contains(arg)) throw new IllegalArgumentException("Unknown option: " + arg);
                    if (!seen.add(arg)) throw new IllegalArgumentException("Repeated option: " + arg);
                    if (arg.equals("--force")) { force = true; continue; }
                    if (++i >= args.length || args[i].isBlank() || args[i].startsWith("--")) throw new IllegalArgumentException("Missing value for " + arg);
                    switch (arg) {
                        case "--key" -> alias = args[i];
                        case "--key-dir" -> keyDirectory = Path.of(args[i]);
                        case "--output" -> destination = args[i];
                    }
                } else {
                    if (source != null) throw new IllegalArgumentException("Specify exactly one input file.");
                    source = arg;
                }
            }
            if (alias == null || source == null || source.isBlank()) throw new IllegalArgumentException("Both --key <alias> and an input file are required.");
            if (alias.isBlank() || alias.equals(".") || alias.equals("..") || alias.contains("/") || alias.contains("\\") || alias.contains(":")) {
                throw new IllegalArgumentException("Use a key alias, not a path; select its folder with --key-dir.");
            }
            Path input = Path.of(source).toAbsolutePath().normalize();
            Path output = (destination == null ? Path.of(source + ".oms") : Path.of(destination)).toAbsolutePath().normalize();
            String keyFilename = alias.toLowerCase(Locale.ROOT).endsWith(".x.509") ? alias : alias + ".x.509";
            Path keyFile = keyDirectory.toAbsolutePath().normalize().resolve(keyFilename);
            try { encrypt(input, output, keyFile, force); }
            catch (IllegalArgumentException ex) { throw new IOException(ex.getMessage(), ex); }
            out.println(output);
            return 0;
        } catch (IllegalArgumentException ex) {
            err.println("Error: " + ex.getMessage()); err.print(HELP); return 2;
        } catch (Exception ex) {
            err.println("Encryption failed: " + ex.getMessage()); return 1;
        }
    }

    private static void encrypt(Path input, Path output, Path keyFile, boolean force) throws Exception {
        if (!Files.isRegularFile(input)) throw new IOException("Input is not a regular file: " + input);
        if (!Files.isRegularFile(keyFile)) throw new IOException("Public key not found: " + keyFile);
        if (Files.size(keyFile) > 16384) throw new IOException("Invalid public key file: " + keyFile);
        RSAPublicKey key = RSAUtils.getFromX509(Files.readAllBytes(keyFile));
        if (key.getModulus().bitLength() < 2048 || key.getModulus().bitLength() > 8192) throw new IOException("RSA public key must be 2048–8192 bits.");
        if (output.equals(input) || output.equals(keyFile) || (Files.exists(output) && (Files.isSameFile(input, output) || Files.isSameFile(keyFile, output)))) {
            throw new IOException("Destination must differ from the input and public key.");
        }
        if (!Files.isDirectory(output.getParent())) throw new IOException("Destination directory does not exist: " + output.getParent());
        if (Files.exists(output, LinkOption.NOFOLLOW_LINKS)) {
            if (!force) throw new IOException("Destination already exists; choose another path or use --force: " + output);
            if (Files.isSymbolicLink(output) || !Files.isRegularFile(output)) throw new IOException("Destination is not a regular file: " + output);
        }
        Path staging = null;
        try (var in = Files.newInputStream(input)) {
            staging = Files.createTempFile(output.getParent(), ".oms-cli-", ".part");
            try (var encrypted = Files.newOutputStream(staging)) { OmsProtocol.encrypt(key, 3, in, encrypted, null, null); }
            if (force) Files.move(staging, output, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            else Files.move(staging, output); // No ATOMIC_MOVE: it permits implementation-specific replacement of an existing target.
        } finally { if (staging != null) Files.deleteIfExists(staging); }
    }
}
