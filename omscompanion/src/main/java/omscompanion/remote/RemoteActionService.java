package omscompanion.remote;

import com.fasterxml.jackson.databind.ObjectMapper;
import omscompanion.nostr.*;
import org.onemoresecret.protocol.*;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.security.*;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/** Local allow-list of armed snapshots. Never accepts a command or a path from the network. */
public final class RemoteActionService implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    public static final Path DEFAULT_ROOT = Path.of("remote-actions").toAbsolutePath().normalize();
    public record Action(String id, String name, String machine, String topic, List<String> relays,
                         String psk, String sender, String nostrKey, String receiverKey, String digest,
                         String interpreter, List<String> arguments, String cwd, int timeout, String suffix, boolean enabled,
                         String recordPublicKey, String uploadServer, int outputLimit) {}
    public record Armed(Action action, byte[] enrollment) {}
    public record ExecutionRecord(Path path, boolean encrypted, long modified) {}
    public interface Runner { String run(Action action, byte[] script) throws Exception; }
    private final Path root;
    private final Map<String, Action> actions = new ConcurrentHashMap<>();
    private final Map<String, NostrConnectionPool> pools = new ConcurrentHashMap<>();
    private final ScheduledExecutorService supervisor = Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService workers = Executors.newFixedThreadPool(4);
    private final Semaphore slots = new Semaphore(4);
    private final Map<String, String> running = new ConcurrentHashMap<>();
    // Protected results cannot be read locally after restart without the user's private key.
    private final Map<String, String> protectedStatuses = Collections.synchronizedMap(new LinkedHashMap<>(256, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, String> eldest) { return size() > 256; }
    });
    private final Runner runner;
    private final RemoteActionManagement management;
    private final BlossomUploader attachmentUploader = new BlossomUploader();
    private FileChannel lockChannel;
    private FileLock lock;
    private static String b64(byte[] b) { return Base64.getEncoder().encodeToString(b); }
    private static byte[] bytes(String b) { return Base64.getDecoder().decode(b); }

    public RemoteActionService(Path root) throws IOException { this(root, null); }
    public RemoteActionService(Path root, Runner runner) throws IOException {
        this.root = root.toAbsolutePath().normalize(); this.runner = runner;
        privateDirectory(this.root); privateDirectory(this.root.resolve("ledger")); privateDirectory(this.root.resolve("running"));
        lockChannel = FileChannel.open(this.root.resolve("listener.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try { lock = lockChannel.tryLock(); } catch (OverlappingFileLockException ex) { lock = null; }
        if (lock == null) { lockChannel.close(); throw new IOException("Remote-action directory already in use"); }
        try (var files = Files.newDirectoryStream(this.root, "*.json")) {
            for (Path file : files) {
                Action a = JSON.readValue(Files.readAllBytes(file), Action.class);
                validate(a); if (!file.getFileName().toString().equals(a.id + ".json")) throw new IOException("Invalid action filename");
                actions.put(a.id, a);
            }
        } catch (Exception ex) { close(); throw ex; }
        try {
            management = new RemoteActionManagement(this.root, (id,event) -> {
                NostrConnectionPool pool=pools.get(id);
                if(pool==null || pool.getConnectedCount()==0) throw new IllegalStateException("No relay connection");
                pool.broadcast(event);
            }, this::applyManagement);
            for(Action a:List.copyOf(actions.values())) management.register(a);
            for(var state:management.states()) applyManagement(state);
        } catch(Exception ex) { close(); throw ex; }
    }
    public static void privateDirectory(Path path) throws IOException {
        if (Files.isSymbolicLink(path)) throw new IOException("Remote-action directories must not be symbolic links");
        Files.createDirectories(path);
        var posix = Files.getFileAttributeView(path, PosixFileAttributeView.class);
        if (posix != null) posix.setPermissions(PosixFilePermissions.fromString("rwx------"));
        var acl = Files.getFileAttributeView(path, AclFileAttributeView.class);
        if (acl != null) {
            var owner = Files.getOwner(path);
            acl.setAcl(List.of(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class))
                    .setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT).build()));
        }
    }
    private static void validate(Action a) throws IOException {
        if (!RemoteExecution.validId(a.id) || a.timeout < 1 || a.timeout > 3600 || a.arguments.size() > 32
                || !List.of(".cmd", ".ps1", ".sh").contains(a.suffix) || !Path.of(a.interpreter).isAbsolute()
                || !Path.of(a.cwd).isAbsolute() || !a.sender.matches("[0-9a-f]{64}") || bytes(a.digest).length != 32)
            throw new IOException("Invalid armed-action configuration");
        NostrPairing.create(a.topic, bytes(a.psk), 60, 86400, a.relays);
        recordKey(a.recordPublicKey);
        BlossomUploader.server(a.uploadServer);
        if (a.outputLimit < 0 || a.outputLimit > 8192) throw new IOException("Output limit must be between 1 and 8192 bytes");
    }
    private static RSAPublicKey recordKey(String encoded) throws IOException {
        if (encoded == null) return null; // Existing jobs keep plaintext records.
        try {
            var key = (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(bytes(encoded)));
            if (key.getModulus().bitLength() < 2048 || key.getModulus().bitLength() > 8192) throw new IOException("Invalid record encryption key size");
            return key;
        } catch (GeneralSecurityException | IllegalArgumentException ex) { throw new IOException("Invalid record encryption public key", ex); }
    }
    public synchronized Armed arm(Path script, String name, String machine, Path interpreter, List<String> arguments,
                                  Path cwd, int timeout, List<String> relays, RSAPublicKey omsPublicKey) throws Exception {
        return arm(script, name, machine, interpreter, arguments, cwd, timeout, relays, omsPublicKey, null);
    }
    public synchronized Armed arm(Path script, String name, String machine, Path interpreter, List<String> arguments,
                                  Path cwd, int timeout, List<String> relays, RSAPublicKey omsPublicKey,
                                  RSAPublicKey recordPublicKey) throws Exception {
        return arm(script,name,machine,interpreter,arguments,cwd,timeout,relays,omsPublicKey,recordPublicKey,BlossomUploader.DEFAULT_SERVER,2048);
    }
    public synchronized Armed arm(Path script, String name, String machine, Path interpreter, List<String> arguments,
                                  Path cwd, int timeout, List<String> relays, RSAPublicKey omsPublicKey,
                                  RSAPublicKey recordPublicKey, String uploadServer, int outputLimit) throws Exception {
        uploadServer = BlossomUploader.server(uploadServer);
        if(outputLimit < 1 || outputLimit > 8192) throw new IOException("Output limit must be between 1 and 8192 bytes");
        String encodedRecordKey = recordPublicKey == null ? null : b64(recordPublicKey.getEncoded());
        recordKey(encodedRecordKey);
        if (Files.isSymbolicLink(script) || !Files.isRegularFile(script) || Files.size(script) > RemoteExecution.MAX_SCRIPT)
            throw new IOException("Select a regular script of at most 1 MiB");
        String filename = script.getFileName().toString().toLowerCase(Locale.ROOT);
        String suffix = filename.substring(filename.lastIndexOf('.'));
        if (!Files.isExecutable(interpreter) || !Files.isDirectory(cwd)) throw new IOException("Invalid interpreter or working directory");
        String id = UUID.randomUUID().toString(), topic = HexFormat.of().formatHex(OmsProtocol.random(32));
        byte[] scriptKey = OmsProtocol.random(32), psk = OmsProtocol.random(32), senderKey = Bip340.generatePrivateKey();
        byte[] nostrKey = Bip340.generatePrivateKey();
        var generator = KeyPairGenerator.getInstance("RSA"); generator.initialize(2048); var receiver = generator.generateKeyPair();
        try {
            List<String> actionRelays = List.copyOf(relays);
            NostrPairing.create(topic, psk, 60, 86400, actionRelays);
            ByteArrayOutputStream sealed = new ByteArrayOutputStream();
            try (InputStream input = Files.newInputStream(script)) {
                byte[] snapshot = OmsProtocol.readRemaining(input, RemoteExecution.MAX_SCRIPT);
                try { OmsProtocol.encryptWithKey(omsPublicKey, 3, new ByteArrayInputStream(snapshot), sealed, scriptKey, null, null); }
                finally { Arrays.fill(snapshot, (byte) 0); }
            }
            byte[] encrypted = sealed.toByteArray();
            byte[] digest = RemoteExecution.digest(encrypted, interpreter.toAbsolutePath().toString(), arguments, cwd.toAbsolutePath().toString(), timeout);
            Action a = new Action(id, name, machine, topic, actionRelays, b64(psk),
                    Bip340.bytesToHex(Bip340.getPublicKey(senderKey)), b64(nostrKey), b64(receiver.getPrivate().getEncoded()), b64(digest),
                    interpreter.toAbsolutePath().toString(), List.copyOf(arguments), cwd.toAbsolutePath().toString(), timeout, suffix, true, encodedRecordKey, uploadServer, outputLimit);
            validate(a);
            RemoteExecution.Enrollment e = new RemoteExecution.Enrollment(id, name, machine, topic,
                    Bip340.bytesToHex(Bip340.getPublicKey(nostrKey)), a.relays, psk, senderKey, receiver.getPublic().getEncoded(), digest, scriptKey);
            byte[] payload = RemoteExecution.encode(e);
            byte[] enrollment;
            try { enrollment = OmsProtocol.seal(omsPublicKey, RemoteExecution.APPLICATION_ENROLLMENT, payload); }
            finally { Arrays.fill(payload, (byte) 0); }
            atomicWrite(root.resolve(id + ".oms"), encrypted);
            atomicWrite(root.resolve(id + ".enrollment"), enrollment);
            atomicWrite(root.resolve(id + ".json"), JSON.writeValueAsBytes(a));
            actions.put(id, a); management.register(a); if (started) listen(management.state(id));
            return new Armed(a, enrollment);
        } finally { Arrays.fill(scriptKey, (byte) 0); Arrays.fill(psk, (byte) 0); Arrays.fill(senderKey, (byte) 0); }
    }
    private volatile boolean started;
    public synchronized void start() {
        if (started) return; started = true;
        management.states().forEach(this::listen);
        supervisor.scheduleWithFixedDelay(() -> {
            try {
                for(var state:management.states()) {
                    NostrConnectionPool p=pools.get(state.id());
                    if(p!=null && p.getConnectedCount()==0) { p.connect(state.relays()); p.subscribe(state.topic()); }
                }
                management.announceAll();
            } catch(Exception ignored) {}
        }, 5, 60, TimeUnit.SECONDS);
    }
    private void listen(RemoteActionManagement.State state) {
        NostrConnectionPool pool=new NostrConnectionPool(true);
        pool.addEventListener(event -> {
            if(event!=null && event.kind==RemoteManagement.KIND) { management.receive(state.id(),event); return; }
            Action a=actions.get(state.id());
            if(a==null) return;
            try {
                if(event==null || event.kind!=25000 || !a.sender.equals(event.pubkey) || !a.topic.equals(event.getTagValue("t"))
                        || event.content==null || event.content.length()>16384 || !event.verify()) return;
                byte[] plain=NostrTransport.decrypt(bytes(event.content),bytes(a.psk),a.topic,event.pubkey,event.createdAt,System.currentTimeMillis()/1000);
                byte[] replyKey=bytes(JSON.readTree(plain).path("reply_key").asText());
                if(replyKey.length==32) receive(a.id,event,json -> publish(a,json,replyKey));
            } catch(Exception ignored) {}
        });
        pools.put(state.id(),pool); pool.connect(state.relays()); pool.subscribe(state.topic());
    }
    public RemoteActionManagement management() { return management; }
    private void applyManagement(RemoteActionManagement.State state) throws IOException {
        Action a=actions.get(state.id());
        if(state.deleted()) {
            actions.remove(state.id());
            for(String extension:List.of(".json",".oms",".enrollment")) Files.deleteIfExists(root.resolve(state.id()+extension));
        } else if(a!=null && a.enabled!=state.enabled()) {
            Action replacement=new Action(a.id,a.name,a.machine,a.topic,a.relays,a.psk,a.sender,a.nostrKey,a.receiverKey,
                    a.digest,a.interpreter,a.arguments,a.cwd,a.timeout,a.suffix,state.enabled(),a.recordPublicKey,a.uploadServer,a.outputLimit);
            atomicWrite(root.resolve(a.id+".json"),JSON.writeValueAsBytes(replacement)); actions.put(a.id,replacement);
        }
    }
    public List<Action> actions() { return actions.values().stream().sorted(Comparator.comparing(Action::name)).toList(); }
    public byte[] enrollment(String id) throws IOException { requireAction(id); return Files.readAllBytes(root.resolve(id + ".enrollment")); }
    private Action requireAction(String id) throws IOException {
        Action a = actions.get(id); if (a == null) throw new IOException("Unknown action"); return a;
    }
    public void setEnabled(String id, boolean enabled) throws IOException {
        requireAction(id); management.change(id,enabled?"enable":"disable");
    }
    /** Applies only to future executions; existing records retain their original protection. */
    public void setRecordPublicKey(String id, RSAPublicKey publicKey) throws IOException {
        synchronized(management) {
            Action a = requireAction(id);
            String encoded = publicKey == null ? null : b64(publicKey.getEncoded());
            recordKey(encoded);
            Action replacement = new Action(a.id, a.name, a.machine, a.topic, a.relays, a.psk, a.sender, a.nostrKey, a.receiverKey,
                    a.digest, a.interpreter, a.arguments, a.cwd, a.timeout, a.suffix, a.enabled, encoded,a.uploadServer,a.outputLimit);
            atomicWrite(root.resolve(id + ".json"), JSON.writeValueAsBytes(replacement)); actions.put(id, replacement);
        }
    }
    public void setOutputPolicy(String id, String server, int limit) throws IOException {
        synchronized(management) {
            if(limit<1 || limit>8192) throw new IOException("Output limit must be between 1 and 8192 bytes");
            Action a=requireAction(id);
            Action replacement=new Action(a.id,a.name,a.machine,a.topic,a.relays,a.psk,a.sender,a.nostrKey,a.receiverKey,
                    a.digest,a.interpreter,a.arguments,a.cwd,a.timeout,a.suffix,a.enabled,a.recordPublicKey,BlossomUploader.server(server),limit);
            atomicWrite(root.resolve(id+".json"),JSON.writeValueAsBytes(replacement)); actions.put(id,replacement);
        }
    }
    public void delete(String id) throws IOException {
        requireAction(id); management.change(id,"delete");
    }
    private void publish(Action a, Map<String, Object> payload, byte[] replyKey) {
        try {
            long now = System.currentTimeMillis() / 1000;
            var json = new LinkedHashMap<>(payload); json.put("v", 1); json.put("msg_id", UUID.randomUUID().toString());
            String pubkey = Bip340.bytesToHex(Bip340.getPublicKey(bytes(a.nostrKey)));
            String content = b64(NostrTransport.encrypt(JSON.writeValueAsBytes(json), replyKey, a.topic, pubkey, now));
            NostrConnectionPool pool = pools.get(a.id);
            if (pool != null) pool.broadcast(NostrEvent.create(bytes(a.nostrKey), 25000, List.of(List.of("t", a.topic)), content, now));
        } catch (Exception ignored) { /* A lost result never authorizes another execution. */ }
    }
    public void receive(String actionId, NostrEvent event, Consumer<Map<String, Object>> reply) {
        Action a = actions.get(actionId);
        if (a == null || !a.enabled || management.state(actionId).deleted() || !management.state(actionId).enabled() || event == null || event.kind != 25000 || !a.sender.equals(event.pubkey)
                || !a.topic.equals(event.getTagValue("t")) || event.content.length() > 16384 || !event.verify()) return;
        byte[] script = null;
        try {
            long now = System.currentTimeMillis() / 1000;
            var message = JSON.readTree(NostrTransport.decrypt(bytes(event.content), bytes(a.psk), a.topic, event.pubkey, event.createdAt, now));
            if (message.path("v").asInt() != 1 || !"remote_execute".equals(message.path("type").asText()) || !a.id.equals(message.path("action_id").asText())
                    || !a.digest.equals(message.path("digest").asText())) return;
            String execution = message.path("execution_id").asText();
            if (bytes(message.path("reply_key").asText()).length != 32) return;
            RemoteExecution.validateAuthorization(a.id, execution, event.createdAt, message.path("expires_at").asLong(), now);
            Path plainLedger = root.resolve("ledger").resolve(execution + ".json");
            Path sealedLedger = root.resolve("ledger").resolve(execution + ".oms");
            Path existing = Files.exists(plainLedger) ? plainLedger : sealedLedger;
            if (Files.exists(existing)) { reply.accept(result(a.id, execution,
                    execution.equals(running.get(a.id)) ? "accepted" : readStatus(existing, execution))); return; }
            Path ledger = a.recordPublicKey == null ? plainLedger : sealedLedger;
            Path encryptedPath = root.resolve(a.id + ".oms");
            if (Files.isSymbolicLink(encryptedPath) || Files.size(encryptedPath) > RemoteExecution.MAX_SCRIPT + 4096) return;
            byte[] encrypted = Files.readAllBytes(encryptedPath);
            if (!MessageDigest.isEqual(bytes(a.digest), RemoteExecution.digest(encrypted, a.interpreter, a.arguments, a.cwd, a.timeout))) return;
            PrivateKey receiver = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(bytes(a.receiverKey)));
            byte[] key = RemoteExecution.openCapsule(receiver, a.id, bytes(a.digest), bytes(message.path("capsule").asText()));
            ByteArrayOutputStream plain = new ByteArrayOutputStream();
            try (var input = new DataInputStream(new ByteArrayInputStream(encrypted))) {
                OmsProtocol.decryptFile(OmsProtocol.readHeader(input), key, input, plain, null, null);
            } finally { Arrays.fill(key, (byte) 0); }
            script = plain.toByteArray();
            synchronized(management) {
                var current=management.state(a.id);
                if(current==null || current.deleted() || !current.enabled()) return;
                if (running.putIfAbsent(a.id, execution) != null) { reply.accept(result(a.id, execution, "busy")); return; }
                if (!slots.tryAcquire()) { running.remove(a.id); reply.accept(result(a.id, execution, "busy")); return; }
                try {
                    // CREATE_NEW + force is the durable, cross-thread claim. A restart never retries a claimed execution.
                    byte[] record = recordBytes(a, execution, "uncertain");
                    try (FileChannel channel = FileChannel.open(ledger, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                        ByteBuffer buffer = ByteBuffer.wrap(record); while (buffer.hasRemaining()) channel.write(buffer); channel.force(true);
                    }
                    forceDirectory(ledger.getParent());
                } catch (Exception ex) {
                    running.remove(a.id); slots.release();
                    if (ex instanceof FileAlreadyExistsException) { reply.accept(result(a.id, execution, readStatus(ledger, execution))); return; }
                    throw ex;
                }
                byte[] snapshot = script; script = null;
                reply.accept(result(a.id, execution, "accepted"));
                workers.submit(() -> {
                    try {
                        ExecutionOutput.Result output;
                        try { output=runner==null ? runProcess(a,snapshot,execution) : ExecutionOutput.Result.statusOnly(runner.run(a,snapshot)); }
                        catch (Exception ex) { output=ExecutionOutput.Result.statusOnly("failed"); }
                        var payload=fitResult(output.payload(a.id,execution));
                        boolean saved=false;
                        try { atomicWrite(ledger,recordBytes(a,payload)); saved=true; }
                        catch (Exception ex) { payload.put("status","uncertain"); }
                        if(saved) {
                            List<String> errors=output.deleteSources();
                            if(!errors.isEmpty()) {
                                var allErrors=new ArrayList<>(output.attachmentErrors()); allErrors.addAll(errors); payload.put("attachment_errors",allErrors);
                                fitResult(payload);
                                try { atomicWrite(ledger,recordBytes(a,payload)); } catch(Exception ex) { payload.put("status","uncertain"); }
                            }
                        }
                        if(a.recordPublicKey!=null) protectedStatuses.put(execution,payload.get("status").toString());
                        running.remove(a.id,execution);
                        reply.accept(payload);
                    } finally { Arrays.fill(snapshot,(byte)0); running.remove(a.id,execution); slots.release(); }
                });
            }
        } catch (Exception ignored) { /* Invalid input fails closed, without execution or secret-bearing logs. */ }
        finally { if (script != null) Arrays.fill(script, (byte) 0); }
    }
    private byte[] recordBytes(Action a, String execution, String status) throws IOException {
        return recordBytes(a,result(a.id,execution,status));
    }
    private byte[] recordBytes(Action a, Map<String,Object> payload) throws IOException {
        byte[] plain = JSON.writeValueAsBytes(payload);
        RSAPublicKey key = recordKey(a.recordPublicKey);
        if (key == null) return plain;
        try {
            ByteArrayOutputStream sealed = new ByteArrayOutputStream();
            OmsProtocol.encrypt(key, 3, new ByteArrayInputStream(plain), sealed, null, null);
            return sealed.toByteArray();
        } finally { Arrays.fill(plain, (byte) 0); }
    }
    private String readStatus(Path path, String execution) throws IOException {
        if (path.toString().endsWith(".oms")) return protectedStatuses.getOrDefault(execution, "uncertain");
        return JSON.readTree(Files.readAllBytes(path)).path("status").asText("uncertain");
    }
    private static Map<String, Object> result(String action, String execution, String status) {
        return Map.of("type", "remote_result", "action_id", action, "execution_id", execution, "status", status);
    }
    public List<String> recentResults() throws IOException {
        return recentRecords().stream().map(record -> {
            if (record.encrypted) return record.path.getFileName() + ": encrypted (decrypt to view)";
            try { return Files.readString(record.path); } catch (IOException ex) { return "Unreadable execution record"; }
        }).toList();
    }
    public List<ExecutionRecord> recentRecords() throws IOException {
        try (var files = Files.list(root.resolve("ledger"))) {
            return files.filter(p -> !Files.isSymbolicLink(p) && Files.isRegularFile(p)
                            && p.getFileName().toString().matches("[0-9a-fA-F-]{36}\\.(json|oms)"))
                    .sorted(Comparator.comparingLong((Path p) -> p.toFile().lastModified()).reversed())
                    .limit(20).map(p -> new ExecutionRecord(p, p.toString().endsWith(".oms"), p.toFile().lastModified())).toList();
        }
    }
    private static Map<String,Object> fitResult(Map<String,Object> data) {
        try {
            while(JSON.writeValueAsBytes(data).length>RemoteAttachment.MAX_RESULT_BYTES) {
                String key = data.getOrDefault("stdout","").toString().length() >= data.getOrDefault("stderr","").toString().length() ? "stdout" : "stderr";
                String value=data.getOrDefault(key,"").toString();
                if(value.isEmpty()) throw new IllegalStateException("Attachment manifest exceeds result budget");
                data.put(key,value.substring(0,value.length()/2)); data.put(key+"_truncated",true);
            }
            return data;
        } catch(IOException ex) { throw new UncheckedIOException(ex); }
    }
    private ExecutionOutput.Result runProcess(Action a, byte[] script, String execution) throws Exception {
        Path staged = Files.createTempFile(root.resolve("running"), a.id + "-", a.suffix);
        try {
            Files.write(staged, script);
            List<String> command = new ArrayList<>(); command.add(a.interpreter); command.addAll(a.arguments); command.add(staged.toString());
            return ExecutionOutput.run(new ProcessBuilder(command).directory(Path.of(a.cwd).toFile()),a.timeout,
                    a.outputLimit==0?2048:a.outputLimit,execution,Path.of(a.cwd),Set.of(root,omscompanion.Main.PUBLIC_KEY_STORAGE.toAbsolutePath().normalize()),
                    a.uploadServer==null || a.uploadServer.isBlank() ? null : encrypted -> {
                        byte[] signer=bytes(a.nostrKey);
                        try { return attachmentUploader.upload(a.uploadServer,encrypted,signer); }
                        finally { Arrays.fill(signer,(byte)0); }
                    });
        } finally {
            Files.deleteIfExists(staged);
        }
    }
    static void atomicWrite(Path target, byte[] bytes) throws IOException {
        Path temp = Files.createTempFile(target.getParent(), ".remote-", ".part");
        try {
            try (FileChannel out = FileChannel.open(temp, StandardOpenOption.WRITE)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes); while (buffer.hasRemaining()) out.write(buffer); out.force(true);
            }
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            forceDirectory(target.getParent());
        } finally { Files.deleteIfExists(temp); }
    }
    private static void forceDirectory(Path directory) throws IOException {
        // POSIX also supports explicitly flushing the parent directory entry.
        if (Files.getFileAttributeView(directory, PosixFileAttributeView.class) == null) return;
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) { channel.force(true); }
    }
    @Override public void close() {
        started = false; supervisor.shutdownNow(); pools.values().forEach(NostrConnectionPool::close); pools.clear(); workers.shutdownNow();
        try { if (lock != null) lock.release(); if (lockChannel != null) lockChannel.close(); } catch (IOException ignored) {}
    }
}
