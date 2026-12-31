package omscompanion.remote;

import com.fasterxml.jackson.databind.ObjectMapper;
import omscompanion.nostr.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import org.onemoresecret.protocol.*;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import javax.crypto.Cipher;
import omscompanion.OmsDataInputStream;
import omscompanion.crypto.KeyRequest;
import omscompanion.crypto.KeyRequestPairing;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.Assert.*;

public class RemoteActionServiceTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static KeyPair oms, recordKeys;
    @BeforeClass public static void keys() throws Exception { var generator = KeyPairGenerator.getInstance("RSA"); generator.initialize(2048); oms = generator.generateKeyPair(); recordKeys = generator.generateKeyPair(); }
    private final AtomicInteger runs = new AtomicInteger();
    private RemoteActionService service;
    private Path root;
    private RemoteActionService.Armed armed;
    private RemoteExecution.Enrollment enrollment;
    @Before public void setup() throws Exception {
        root = temp.newFolder("actions with spaces").toPath();
        service = new RemoteActionService(root, (a, script) -> { assertEquals("echo example", new String(script)); runs.incrementAndGet(); return "exit:0"; });
        Path script = temp.newFile("example.sh").toPath(); Files.writeString(script, "echo example");
        Path java = Path.of(System.getProperty("java.home"), "bin", System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java");
        armed = service.arm(script, "Example", "Test machine", java, List.of(), root, 60,
                List.of("wss://execution-relay.example.com"), (RSAPublicKey) oms.getPublic());
        decodeEnrollment(armed);
    }
    private void decodeEnrollment(RemoteActionService.Armed armed) throws Exception {
        if (enrollment != null) enrollment.wipe();
        try (var in = new DataInputStream(new ByteArrayInputStream(armed.enrollment()))) {
            var header = OmsProtocol.readHeader(in); byte[] key = OmsProtocol.rsa(javax.crypto.Cipher.DECRYPT_MODE, oms.getPrivate(), header.wrappedKey);
            var payload = new DataInputStream(new ByteArrayInputStream(OmsProtocol.open(header, key, OmsProtocol.readRemaining(in, 65536))));
            assertEquals(RemoteExecution.APPLICATION_ENROLLMENT, OmsProtocol.readApplication(payload));
            enrollment = RemoteExecution.decode(OmsProtocol.readRemaining(payload, 65536)); Arrays.fill(key, (byte) 0);
        }
    }
    @After public void close() { service.close(); if (enrollment != null) enrollment.wipe(); }
    private Map<String, Object> message(String execution) throws Exception {
        return new LinkedHashMap<>(Map.of("v", 1, "msg_id", execution, "type", "remote_execute", "action_id", enrollment.id,
                "execution_id", execution, "digest", Base64.getEncoder().encodeToString(enrollment.digest),
                "expires_at", System.currentTimeMillis() / 1000 + 45,
                "capsule", Base64.getEncoder().encodeToString(RemoteExecution.capsule(enrollment)),
                "reply_key", Base64.getEncoder().encodeToString(OmsProtocol.random(32))));
    }
    private NostrEvent event(Map<String, Object> message) throws Exception {
        long now = System.currentTimeMillis() / 1000;
        String pubkey = Bip340.bytesToHex(Bip340.getPublicKey(enrollment.senderKey));
        String content = Base64.getEncoder().encodeToString(NostrTransport.encrypt(JSON.writeValueAsBytes(message), enrollment.psk, enrollment.topic, pubkey, now));
        return NostrEvent.create(enrollment.senderKey, 25000, List.of(List.of("t", enrollment.topic)), content, now);
    }
    @Test public void executesVerifiedSnapshotAndReturnsResult() throws Exception {
        BlockingQueue<String> replies = new LinkedBlockingQueue<>();
        service.receive(enrollment.id, event(message(UUID.randomUUID().toString())), r -> replies.add(r.get("status").toString()));
        assertEquals("accepted", replies.poll(3, TimeUnit.SECONDS)); assertEquals("exit:0", replies.poll(3, TimeUnit.SECONDS)); assertEquals(1, runs.get());
    }
    @Test public void duplicatesAndRestartNeverExecuteAgain() throws Exception {
        BlockingQueue<String> replies = new LinkedBlockingQueue<>(); var request = message(UUID.randomUUID().toString());
        service.receive(enrollment.id, event(request), r -> replies.add(r.get("status").toString()));
        replies.poll(3, TimeUnit.SECONDS); assertEquals("exit:0", replies.poll(3, TimeUnit.SECONDS));
        service.close(); service = new RemoteActionService(root, (a, script) -> { runs.incrementAndGet(); return "exit:0"; });
        service.receive(enrollment.id, event(request), r -> replies.add(r.get("status").toString()));
        assertEquals("exit:0", replies.poll(3, TimeUnit.SECONDS)); assertEquals(1, runs.get());
    }
    @Test public void separateAuthorizationsCanRepeatAction() throws Exception {
        BlockingQueue<String> replies = new LinkedBlockingQueue<>();
        for (int i = 0; i < 2; i++) {
            service.receive(enrollment.id, event(message(UUID.randomUUID().toString())), r -> replies.add(r.get("status").toString()));
            assertEquals("accepted", replies.poll(3, TimeUnit.SECONDS)); assertEquals("exit:0", replies.poll(3, TimeUnit.SECONDS));
        }
        assertEquals(2, runs.get());
    }
    @Test public void rejectsTamperingExpiredWrongTargetAndBadSignature() throws Exception {
        var expired = message(UUID.randomUUID().toString()); expired.put("expires_at", System.currentTimeMillis() / 1000 - 1);
        service.receive(enrollment.id, event(expired), r -> fail("Expired authorization accepted"));
        var other = message(UUID.randomUUID().toString()); other.put("action_id", UUID.randomUUID().toString());
        service.receive(enrollment.id, event(other), r -> fail("Wrong target accepted"));
        var bad = event(message(UUID.randomUUID().toString())); bad.sig = "0".repeat(128);
        service.receive(enrollment.id, bad, r -> fail("Bad signature accepted"));
        Path script = root.resolve(enrollment.id + ".oms"); byte[] encrypted = Files.readAllBytes(script); encrypted[encrypted.length - 1] ^= 1; Files.write(script, encrypted);
        service.receive(enrollment.id, event(message(UUID.randomUUID().toString())), r -> fail("Changed snapshot accepted"));
        assertEquals(0, runs.get());
    }
    @Test public void disablingRevokesEnrollment() throws Exception {
        service.setEnabled(enrollment.id, false);
        service.receive(enrollment.id, event(message(UUID.randomUUID().toString())), r -> fail("Disabled action accepted"));
        assertEquals(0, runs.get());
    }
    private NostrEvent managementEvent(String operation, String change, long revision, byte[] signer, long createdAt) throws Exception {
        String author=Bip340.bytesToHex(Bip340.getPublicKey(signer));
        byte[] key=RemoteManagement.key(enrollment.psk,enrollment.id);
        var data=Map.of("v",1,"type","remote_management_command","action_id",enrollment.id,
                "operation_id",operation,"change",change,"expected_revision",revision);
        String content=Base64.getEncoder().encodeToString(NostrTransport.encrypt(JSON.writeValueAsBytes(data),key,enrollment.topic,author,createdAt));
        return NostrEvent.create(signer,RemoteManagement.KIND,List.of(List.of("t",enrollment.topic),List.of("d",enrollment.topic+":command:"+operation)),content,createdAt);
    }
    private NostrEvent managementEvent(String operation,String change,long revision) throws Exception {
        return managementEvent(operation,change,revision,enrollment.senderKey,System.currentTimeMillis()/1000);
    }
    @Test public void phoneCanDisableAndReenableWithoutExecutingAndDuplicatesAreHarmless() throws Exception {
        String operation=UUID.randomUUID().toString();
        NostrEvent disable=managementEvent(operation,"disable",0);
        service.management().receive(enrollment.id,disable);
        assertFalse(service.actions().get(0).enabled()); assertEquals(1,service.management().state(enrollment.id).revision());
        service.management().receive(enrollment.id,disable);
        assertEquals(1,service.management().state(enrollment.id).revision());
        service.receive(enrollment.id,event(message(UUID.randomUUID().toString())),r -> fail("Disabled action executed"));
        service.management().receive(enrollment.id,managementEvent(UUID.randomUUID().toString(),"enable",1));
        assertTrue(service.actions().get(0).enabled()); assertEquals(2,service.management().state(enrollment.id).revision());
        service.management().receive(enrollment.id,disable); // Replay cannot undo a later change.
        assertTrue(service.actions().get(0).enabled()); assertEquals(0,runs.get());
    }
    @Test public void concurrentStaleChangeCannotUndoCompanionChangeEvenAfterRestart() throws Exception {
        var oldEnable=managementEvent(UUID.randomUUID().toString(),"enable",0);
        service.setEnabled(enrollment.id,false);
        service.close(); service=new RemoteActionService(root);
        service.management().receive(enrollment.id,oldEnable);
        assertFalse(service.actions().get(0).enabled()); assertEquals(1,service.management().state(enrollment.id).revision());
    }
    @Test public void phoneDeletionRetainsEncryptedTombstoneWithoutExecutableSecrets() throws Exception {
        service.management().receive(enrollment.id,managementEvent(UUID.randomUUID().toString(),"delete",0));
        assertTrue(service.actions().isEmpty());
        for(String suffix:List.of(".json",".oms",".enrollment")) assertFalse(Files.exists(root.resolve(enrollment.id+suffix)));
        assertTrue(Files.exists(root.resolve("management").resolve(enrollment.id+".sealed")));
        service.close(); service=new RemoteActionService(root);
        var tombstone=service.management().state(enrollment.id);
        assertTrue(tombstone.deleted()); assertFalse(tombstone.enabled());
        String serialized=JSON.writeValueAsString(tombstone);
        assertFalse(serialized.contains(armed.action().psk())); assertFalse(serialized.contains(armed.action().receiverKey()));
        service.management().receive(enrollment.id,managementEvent(UUID.randomUUID().toString(),"enable",1));
        assertTrue(service.actions().isEmpty()); assertEquals(1,service.management().state(enrollment.id).revision());
    }
    @Test public void offlineManagementAcceptsDelayedDeliveryButNotExpiredCommandsOrAnotherSigner() throws Exception {
        long now=System.currentTimeMillis()/1000;
        service.management().receive(enrollment.id,managementEvent(UUID.randomUUID().toString(),"disable",0,Bip340.generatePrivateKey(),now));
        assertEquals(0,service.management().state(enrollment.id).revision());
        var bad=managementEvent(UUID.randomUUID().toString(),"disable",0); bad.sig="0".repeat(128);
        service.management().receive(enrollment.id,bad);
        service.management().receive(enrollment.id,managementEvent(UUID.randomUUID().toString(),"disable",0,enrollment.senderKey,now-RemoteManagement.RETENTION_SECONDS-1));
        assertEquals(0,service.management().state(enrollment.id).revision());
        service.management().receive(enrollment.id,managementEvent(UUID.randomUUID().toString(),"disable",0,enrollment.senderKey,now-86400));
        assertFalse(service.actions().get(0).enabled()); assertEquals(1,service.management().state(enrollment.id).revision());
    }
    @Test public void companionStateIsSignedAndEncryptedAndViewOnlyReceiptsCannotChangeIt() throws Exception {
        List<NostrEvent> published=new ArrayList<>();
        RemoteActionManagement manager=new RemoteActionManagement(root,(id,event) -> published.add(event),state -> {});
        manager.register(armed.action()); manager.change(enrollment.id,"disable");
        NostrEvent state=published.get(published.size()-1); assertTrue(state.verify()); assertEquals(RemoteManagement.KIND,state.kind);
        assertEquals(enrollment.receiver,state.pubkey);
        byte[] key=RemoteManagement.key(enrollment.psk,enrollment.id);
        var decoded=JSON.readTree(RemoteManagement.decrypt(Base64.getDecoder().decode(state.content),key,enrollment.topic,state.pubkey,state.createdAt,state.createdAt));
        assertEquals(1,decoded.path("revision").asLong()); assertFalse(decoded.path("enabled").asBoolean());
        byte[] viewer=Bip340.generatePrivateKey();
        manager.receive(enrollment.id,managementEvent(UUID.randomUUID().toString(),"enable",1,viewer,state.createdAt));
        assertFalse(manager.state(enrollment.id).enabled());
        var receipt=Map.of("v",1,"type","remote_management_seen","action_id",enrollment.id,"revision",1);
        String author=Bip340.bytesToHex(Bip340.getPublicKey(viewer));
        String content=Base64.getEncoder().encodeToString(NostrTransport.encrypt(JSON.writeValueAsBytes(receipt),key,enrollment.topic,author,state.createdAt));
        manager.receive(enrollment.id,NostrEvent.create(viewer,RemoteManagement.KIND,List.of(List.of("t",enrollment.topic),List.of("d",enrollment.topic+":receipt")),content,state.createdAt));
        assertEquals(1,manager.state(enrollment.id).seenRevision()); assertFalse(manager.state(enrollment.id).enabled());
    }
    @Test public void journalWinsAfterCrashBeforeActionFileMaterialization() throws Exception {
        RemoteActionManagement manager=new RemoteActionManagement(root,(id,event) -> {},state -> { throw new IOException("Simulated crash"); });
        manager.register(armed.action());
        assertThrows(IOException.class,() -> manager.change(enrollment.id,"delete"));
        assertTrue(Files.exists(root.resolve(enrollment.id+".json")));
        service.close(); service=new RemoteActionService(root);
        assertTrue(service.actions().isEmpty()); assertTrue(service.management().state(enrollment.id).deleted());
        assertFalse(Files.exists(root.resolve(enrollment.id+".json")));
    }
    @Test public void independentNodeManagementFixtureMatchesWithoutWeakeningExecutionTransport() throws Exception {
        var f=JSON.readTree(Files.readAllBytes(Path.of(System.getProperty("oms.fixtures")).resolveSibling("remote-management-v1.json")));
        byte[] psk=Base64.getDecoder().decode(f.path("psk").asText());
        byte[] key=RemoteManagement.key(psk,f.path("action").asText());
        assertEquals(f.path("key").asText(),HexFormat.of().formatHex(key));
        assertFalse(Arrays.equals(psk,key));
        assertFalse(Arrays.equals(key,RemoteManagement.key(psk,UUID.randomUUID().toString())));
        byte[] encrypted=Base64.getDecoder().decode(f.path("encrypted").asText());
        String topic=f.path("topic").asText(), author=f.path("author").asText(); long created=f.path("created_at").asLong();
        assertEquals(f.path("plain").asText(),new String(RemoteManagement.decrypt(encrypted,key,topic,author,created,created+86400),java.nio.charset.StandardCharsets.UTF_8));
        assertThrows(IllegalArgumentException.class,() -> NostrTransport.decrypt(encrypted,key,topic,author,created,created+86400));
        assertThrows(IllegalArgumentException.class,() -> RemoteManagement.decrypt(encrypted,key,topic,author,created,created+RemoteManagement.RETENTION_SECONDS+1));
        assertThrows(IllegalArgumentException.class,() -> RemoteManagement.decrypt(encrypted,key,"3".repeat(64),author,created,created));
        assertThrows(IllegalArgumentException.class,() -> RemoteManagement.decrypt(encrypted,psk,topic,author,created,created));
    }
    @Test public void crashClaimIsUncertainAndNotRetried() throws Exception {
        String execution = UUID.randomUUID().toString();
        Files.writeString(root.resolve("ledger").resolve(execution + ".json"), "{\"status\":\"uncertain\"}");
        BlockingQueue<String> replies = new LinkedBlockingQueue<>();
        service.receive(enrollment.id, event(message(execution)), r -> replies.add(r.get("status").toString()));
        assertEquals("uncertain", replies.poll(3, TimeUnit.SECONDS)); assertEquals(0, runs.get());
    }
    @Test public void preventsTwoListenersUsingSameDirectory() throws Exception {
        assertThrows(IOException.class, () -> new RemoteActionService(root));
    }
    @Test public void explicitRelaysAreEnrolledAndPersistIndependentlyOfPairingDefaults() throws Exception {
        List<String> expected = List.of("wss://execution-relay.example.com");
        String previous = omscompanion.Main.properties.getProperty("nostr_relays");
        try {
            omscompanion.Main.properties.setProperty("nostr_relays", "wss://other-pairing-relay.example.com");
            assertEquals(expected, armed.action().relays()); assertEquals(expected, enrollment.relays);
            service.close(); service = new RemoteActionService(root);
            assertEquals(expected, service.actions().get(0).relays());
            decodeEnrollment(new RemoteActionService.Armed(armed.action(), service.enrollment(enrollment.id)));
            assertEquals(expected, enrollment.relays);
        } finally {
            if (previous == null) omscompanion.Main.properties.remove("nostr_relays");
            else omscompanion.Main.properties.setProperty("nostr_relays", previous);
        }
    }
    @Test public void invalidOrEmptyRelaysAreRejectedWithoutArmingAnotherAction() throws Exception {
        var a = armed.action();
        for (List<String> relays : List.of(List.<String>of(), List.of("ws://insecure.example.com"),
                List.of("wss://user:password@relay.example.com"), List.of("not-a-url"))) {
            assertThrows(IOException.class, () -> service.arm(temp.getRoot().toPath().resolve("example.sh"), "Invalid relays", "Test machine",
                    Path.of(a.interpreter()), List.of(), root, 60, relays, (RSAPublicKey) oms.getPublic()));
        }
        assertEquals(1, service.actions().size());
        try (var files = Files.list(root)) { assertEquals(1, files.filter(p -> p.toString().endsWith(".enrollment")).count()); }
    }
    @Test public void realInterpreterHandlesPathsWithSpacesAndExitCodes() throws Exception {
        service.close(); service = new RemoteActionService(root);
        boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
        Path script = temp.newFile(windows ? "exit.cmd" : "exit.sh").toPath();
        Files.writeString(script, windows ? "@echo off\r\nexit /b 7\r\n" : "exit 7\n");
        Path interpreter = Path.of(windows ? System.getenv("ComSpec") : "/bin/sh");
        decodeEnrollment(service.arm(script, "Exit code test", "Local test", interpreter, windows ? List.of("/d", "/c") : List.of(), root, 5,
                List.of("wss://execution-relay.example.com"), (RSAPublicKey) oms.getPublic()));
        BlockingQueue<String> replies = new LinkedBlockingQueue<>();
        service.receive(enrollment.id, event(message(UUID.randomUUID().toString())), r -> replies.add(r.get("status").toString()));
        assertEquals("accepted", replies.poll(3, TimeUnit.SECONDS)); assertEquals("exit:7", replies.poll(8, TimeUnit.SECONDS));
    }
    @Test public void realInterpreterStoresOutputInsideProtectedResultAndPersistsOutputPolicy() throws Exception {
        service.close(); service = new RemoteActionService(root);
        boolean windows=System.getProperty("os.name").toLowerCase().contains("win");
        Path script=temp.newFile(windows?"output.cmd":"output.sh").toPath();
        Files.writeString(script,windows?"@echo off\r\necho captured stdout\r\necho captured stderr 1>&2\r\nexit /b 0\r\n":"echo captured stdout\necho captured stderr >&2\nexit 0\n");
        var job=service.arm(script,"Output test","Local",Path.of(windows?System.getenv("ComSpec"):"/bin/sh"),windows?List.of("/d","/c"):List.of(),root,5,
                List.of("wss://execution-relay.example.com"),(RSAPublicKey)oms.getPublic(),(RSAPublicKey)recordKeys.getPublic(),"",1024);
        decodeEnrollment(job); String execution=UUID.randomUUID().toString();
        BlockingQueue<Map<String,Object>> replies=new LinkedBlockingQueue<>();
        service.receive(enrollment.id,event(message(execution)),replies::add);
        assertEquals("accepted",replies.poll(3,TimeUnit.SECONDS).get("status"));
        var result=replies.poll(8,TimeUnit.SECONDS);assertNotNull(result);assertEquals("exit:0",result.get("status"));
        assertTrue(result.get("stdout").toString().contains("captured stdout"));assertTrue(result.get("stderr").toString().contains("captured stderr"));
        Path sealed=root.resolve("ledger").resolve(execution+".oms");var record=JSON.readTree(openRecord(sealed));
        assertEquals(result.get("stdout"),record.path("stdout").asText());assertFalse(Files.exists(root.resolve("ledger").resolve(execution+".json")));
        service.setOutputPolicy(enrollment.id,"https://files.example",4096);service.setEnabled(enrollment.id,false);service.setEnabled(enrollment.id,true);
        service.close();service=new RemoteActionService(root);
        var restored=service.actions().stream().filter(a->a.id().equals(enrollment.id)).findFirst().orElseThrow();
        assertEquals("https://files.example/",restored.uploadServer());assertEquals(4096,restored.outputLimit());
        assertThrows(IllegalArgumentException.class,()->service.setOutputPolicy(enrollment.id,"http://insecure.example",100));
    }
    private Path executeProtected(String execution) throws Exception {
        service.setRecordPublicKey(enrollment.id, (RSAPublicKey) recordKeys.getPublic());
        BlockingQueue<String> replies = new LinkedBlockingQueue<>();
        service.receive(enrollment.id, event(message(execution)), r -> replies.add(r.get("status").toString()));
        assertEquals("accepted", replies.poll(3, TimeUnit.SECONDS)); assertEquals("exit:0", replies.poll(3, TimeUnit.SECONDS));
        return root.resolve("ledger").resolve(execution + ".oms");
    }
    private byte[] openRecord(Path path) throws Exception {
        try (var in = new DataInputStream(Files.newInputStream(path))) {
            var header = OmsProtocol.readHeader(in);
            byte[] key = OmsProtocol.rsa(Cipher.DECRYPT_MODE, recordKeys.getPrivate(), header.wrappedKey);
            try (var out = new ByteArrayOutputStream()) {
                OmsProtocol.decryptFile(header, key, in, out, null, null); return out.toByteArray();
            } finally { Arrays.fill(key, (byte) 0); }
        }
    }
    // Simulates only OMS's existing authenticated key response; no phone or relays required.
    private byte[] keyReply(byte[] message, boolean paired) throws Exception {
        var request = OmsProtocol.readRequest(message);
        assertEquals(paired ? 11 : 4, request.applicationId); assertEquals(1, request.targetProtocol);
        try (var in = new OmsDataInputStream(new ByteArrayInputStream(request.legacy))) {
            in.readUnsignedShort(); in.readString();
            PublicKey transportKey = paired ? null : KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(in.readByteArray()));
            assertArrayEquals(OmsProtocol.fingerprint((RSAPublicKey) recordKeys.getPublic()), in.readByteArray());
            assertEquals(2, in.readUnsignedShort()); if (!paired) assertEquals(2, in.readUnsignedShort());
            byte[] key = OmsProtocol.rsa(Cipher.DECRYPT_MODE, recordKeys.getPrivate(), in.readByteArray());
            try { return OmsProtocol.reply(request.id, paired, paired ? key : OmsProtocol.rsa(Cipher.ENCRYPT_MODE, transportKey, key)); }
            finally { Arrays.fill(key, (byte) 0); }
        }
    }
    @Test public void protectedResultsUseIndependentPublicKeyWithoutPlaintextSidecar() throws Exception {
        String execution = UUID.randomUUID().toString(); Path sealed = executeProtected(execution);
        assertTrue(Files.exists(sealed)); assertFalse(Files.exists(root.resolve("ledger").resolve(execution + ".json")));
        byte[] encrypted = Files.readAllBytes(sealed); assertTrue(OmsProtocol.hasMagic(encrypted));
        String raw = new String(encrypted, java.nio.charset.StandardCharsets.ISO_8859_1);
        assertFalse(raw.contains("exit:0")); assertFalse(raw.contains(enrollment.id));
        var result = JSON.readTree(openRecord(sealed));
        assertEquals(execution, result.path("execution_id").asText()); assertEquals("exit:0", result.path("status").asText());
        assertTrue(service.recentRecords().get(0).encrypted()); assertFalse(service.recentResults().get(0).contains("exit:0"));
        try (var in = new DataInputStream(new ByteArrayInputStream(encrypted))) {
            var header = OmsProtocol.readHeader(in);
            assertThrows(RuntimeException.class, () -> OmsProtocol.rsa(Cipher.DECRYPT_MODE, oms.getPrivate(), header.wrappedKey));
        }
        try (var files = Files.list(root.resolve("ledger"))) { assertEquals(1, files.count()); }
    }
    @Test public void protectedRecordsOpenUsingPairedAndQrKeyRequestsAndRejectInvalidReplies() throws Exception {
        Path sealed = executeProtected(UUID.randomUUID().toString()); byte[] expected = openRecord(sealed);
        var paired = new KeyRequestPairing(sealed.toFile());
        try (var output = new ByteArrayOutputStream()) {
            paired.onReply(output, keyReply(paired.getMessage(), true)); assertArrayEquals(expected, output.toByteArray());
        }
        var qr = new KeyRequest(sealed.toFile()); byte[] reply = keyReply(qr.getMessage(), false);
        try (var output = new ByteArrayOutputStream()) {
            qr.onReply(output, reply); assertArrayEquals(expected, output.toByteArray());
        }
        byte[] wrongRequest = reply.clone(); wrongRequest[20] ^= 1;
        assertThrows(IOException.class, () -> qr.onReply(new ByteArrayOutputStream(), wrongRequest));
        byte[] tampered = Files.readAllBytes(sealed); tampered[tampered.length - 1] ^= 1; Files.write(sealed, tampered);
        assertThrows(IllegalArgumentException.class, () -> qr.onReply(new ByteArrayOutputStream(), reply));
    }
    @Test public void encryptedClaimsBlockReplayAcrossRestartAndProtectionChanges() throws Exception {
        String execution = UUID.randomUUID().toString(); executeProtected(execution);
        var request = event(message(execution)); BlockingQueue<String> replies = new LinkedBlockingQueue<>();
        service.receive(enrollment.id, request, r -> replies.add(r.get("status").toString()));
        assertEquals("exit:0", replies.poll(3, TimeUnit.SECONDS));
        service.setRecordPublicKey(enrollment.id, null);
        service.receive(enrollment.id, request, r -> replies.add(r.get("status").toString()));
        assertEquals("exit:0", replies.poll(3, TimeUnit.SECONDS));
        service.close(); service = new RemoteActionService(root, (a, script) -> { runs.incrementAndGet(); return "exit:0"; });
        service.receive(enrollment.id, request, r -> replies.add(r.get("status").toString()));
        assertEquals("uncertain", replies.poll(3, TimeUnit.SECONDS)); assertEquals(1, runs.get());
    }
    @Test public void recordProtectionSurvivesRestartAndEnableChangesWithoutReenrollment() throws Exception {
        byte[] originalEnrollment = service.enrollment(enrollment.id);
        service.setRecordPublicKey(enrollment.id, (RSAPublicKey) recordKeys.getPublic());
        service.setEnabled(enrollment.id, false); service.setEnabled(enrollment.id, true);
        service.close(); service = new RemoteActionService(root);
        assertEquals(Base64.getEncoder().encodeToString(recordKeys.getPublic().getEncoded()), service.actions().get(0).recordPublicKey());
        assertArrayEquals(originalEnrollment, service.enrollment(enrollment.id));
    }
    @Test public void oldJobDefinitionsAndPlainRecordsRemainReadable() throws Exception {
        Path definition = root.resolve(enrollment.id + ".json");
        var json = (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(Files.readAllBytes(definition)); json.remove("recordPublicKey");
        service.close(); Files.write(definition, JSON.writeValueAsBytes(json));
        service = new RemoteActionService(root, (a, script) -> "exit:0"); assertNull(service.actions().get(0).recordPublicKey());
        String execution = UUID.randomUUID().toString(); BlockingQueue<String> replies = new LinkedBlockingQueue<>();
        service.receive(enrollment.id, event(message(execution)), r -> replies.add(r.get("status").toString()));
        replies.poll(3, TimeUnit.SECONDS); assertEquals("exit:0", replies.poll(3, TimeUnit.SECONDS));
        assertFalse(service.recentRecords().get(0).encrypted()); assertTrue(service.recentResults().get(0).contains("exit:0"));
        Path original = root.resolve("ledger").resolve(execution + ".json"); byte[] previous = Files.readAllBytes(original);
        executeProtected(UUID.randomUUID().toString()); assertArrayEquals(previous, Files.readAllBytes(original));
        assertEquals(2, service.recentRecords().size());
    }
    @Test public void invalidRecordKeyFailsClosedInsteadOfDisablingProtection() throws Exception {
        service.setRecordPublicKey(enrollment.id, (RSAPublicKey) recordKeys.getPublic());
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA"); generator.initialize(1024);
        assertThrows(IOException.class, () -> service.setRecordPublicKey(enrollment.id, (RSAPublicKey) generator.generateKeyPair().getPublic()));
        assertNotNull(service.actions().get(0).recordPublicKey());
        Path definition = root.resolve(enrollment.id + ".json");
        var json = (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(Files.readAllBytes(definition)); json.put("recordPublicKey", "broken");
        service.close(); Files.write(definition, JSON.writeValueAsBytes(json));
        assertThrows(IOException.class, () -> new RemoteActionService(root));
    }
    @Test public void newJobCanEnableRecordEncryptionAndItsClaimIsEncryptedBeforeLaunch() throws Exception {
        service.close(); CountDownLatch release = new CountDownLatch(1);
        service = new RemoteActionService(root, (a, script) -> { release.await(3, TimeUnit.SECONDS); return "exit:0"; });
        var a = armed.action();
        var protectedJob = service.arm(temp.getRoot().toPath().resolve("example.sh"), "Protected", "Test machine", Path.of(a.interpreter()),
                a.arguments(), root, 60, a.relays(), (RSAPublicKey) oms.getPublic(), (RSAPublicKey) recordKeys.getPublic());
        decodeEnrollment(protectedJob);
        String execution = UUID.randomUUID().toString(); BlockingQueue<String> replies = new LinkedBlockingQueue<>();
        try {
            service.receive(enrollment.id, event(message(execution)), r -> replies.add(r.get("status").toString()));
            assertEquals("accepted", replies.poll(3, TimeUnit.SECONDS));
            Path claim = root.resolve("ledger").resolve(execution + ".oms");
            assertEquals("uncertain", JSON.readTree(openRecord(claim)).path("status").asText());
        } finally { release.countDown(); }
        assertEquals("exit:0", replies.poll(3, TimeUnit.SECONDS));
    }
}
