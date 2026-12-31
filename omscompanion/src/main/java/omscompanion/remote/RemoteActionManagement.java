package omscompanion.remote;

import com.fasterxml.jackson.databind.ObjectMapper;
import omscompanion.nostr.*;
import org.onemoresecret.protocol.*;
import javax.crypto.Cipher;
import javax.crypto.spec.*;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.function.BiConsumer;

/** Durable, encrypted management journal. Contains no script key, RSA private key or execution PSK. */
public final class RemoteActionManagement {
    private static final ObjectMapper JSON = new ObjectMapper();
    public record State(String id, String topic, List<String> relays, String key, String sender,
                        String signer, long revision, boolean enabled, boolean deleted,
                        String operation, long seenRevision) {}
    public interface Apply { void apply(State state) throws IOException; }
    private final Path directory;
    private final byte[] storageKey;
    private final Map<String, State> states = new LinkedHashMap<>();
    private final BiConsumer<String,NostrEvent> publish;
    private final Apply apply;
    private final Map<String,Long> announced=new HashMap<>();

    public RemoteActionManagement(Path root, BiConsumer<String,NostrEvent> publish, Apply apply) throws IOException {
        directory=root.resolve("management"); RemoteActionService.privateDirectory(directory);
        this.publish=publish; this.apply=apply;
        Path key=directory.resolve("storage.key");
        if (!Files.exists(key)) RemoteActionService.atomicWrite(key, OmsProtocol.random(32));
        storageKey=Files.readAllBytes(key);
        if(storageKey.length!=32) throw new IOException("Invalid management storage key");
        try(var files=Files.newDirectoryStream(directory,"*.sealed")) {
            for(Path file:files) {
                State state=JSON.readValue(open(Files.readAllBytes(file)),State.class);
                if(!RemoteExecution.validId(state.id) || !file.getFileName().toString().equals(state.id+".sealed")) throw new IOException("Invalid management journal");
                states.put(state.id,state);
            }
        }
    }
    private byte[] open(byte[] data) throws IOException {
        try {
            if(data.length<28) throw new IOException("Invalid management journal");
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE,new SecretKeySpec(storageKey,"AES"),new GCMParameterSpec(128,Arrays.copyOf(data,12)));
            cipher.updateAAD("OMS management journal v1".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            return cipher.doFinal(data,12,data.length-12);
        } catch(java.security.GeneralSecurityException ex) { throw new IOException("Cannot open management journal",ex); }
    }
    private void save(State state) throws IOException {
        try {
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding"); cipher.init(Cipher.ENCRYPT_MODE,new SecretKeySpec(storageKey,"AES"));
            cipher.updateAAD("OMS management journal v1".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            byte[] plain=JSON.writeValueAsBytes(state), encrypted;
            try { encrypted=cipher.doFinal(plain); } finally { Arrays.fill(plain,(byte)0); }
            byte[] data=new byte[12+encrypted.length]; System.arraycopy(cipher.getIV(),0,data,0,12); System.arraycopy(encrypted,0,data,12,encrypted.length);
            RemoteActionService.atomicWrite(directory.resolve(state.id+".sealed"),data);
            states.put(state.id,state);
        } catch(java.security.GeneralSecurityException ex) { throw new IOException("Cannot save management journal",ex); }
    }
    public synchronized void register(RemoteActionService.Action a) throws IOException {
        if(states.containsKey(a.id())) return;
        byte[] psk=decode(a.psk()), key=RemoteManagement.key(psk,a.id());
        try { save(new State(a.id(),a.topic(),a.relays(),encode(key),a.sender(),a.nostrKey(),0,a.enabled(),false,"",-1)); }
        finally { Arrays.fill(psk,(byte)0); Arrays.fill(key,(byte)0); }
    }
    public synchronized List<State> states() { return List.copyOf(states.values()); }
    public synchronized State state(String id) { return states.get(id); }
    public synchronized String delivery(String id) {
        State s=states.get(id); return s==null?"": "revision "+s.revision+(s.seenRevision>=s.revision?" · received by phone":" · awaiting phone receipt");
    }
    public synchronized void change(String id,String change) throws IOException {
        State s=Objects.requireNonNull(states.get(id),"Unknown action");
        if(s.deleted) throw new IOException("Action was revoked; enroll a new action to restore it");
        update(s,change,UUID.randomUUID().toString());
    }
    private void update(State s,String change,String operation) throws IOException {
        RemoteManagement.validateCommand(s.id,operation,change,s.revision);
        State next=new State(s.id,s.topic,s.relays,s.key,s.sender,s.signer,Math.addExact(s.revision,1),"enable".equals(change),"delete".equals(change),operation,-1);
        // Journal first: even if materialized action-file cleanup fails, execution consults this state.
        save(next); apply.apply(next); announce(next,operation,"applied"); announce(next,operation,"snapshot");
    }
    public synchronized void receive(String id,NostrEvent event) {
        try {
            State s=states.get(id);
            if(s==null || event==null || event.kind!=RemoteManagement.KIND || event.content==null || event.content.length()>12000 ||
                    !s.topic.equals(event.getTagValue("t")) || !event.verify()) return;
            var message=JSON.readTree(RemoteManagement.decrypt(decode(event.content),decode(s.key),s.topic,event.pubkey,event.createdAt,System.currentTimeMillis()/1000));
            if(message.path("v").asInt()!=1 || !s.id.equals(message.path("action_id").asText())) return;
            String type=message.path("type").asText();
            if("remote_management_seen".equals(type)) {
                // Receipt proves knowledge of the management key only. It cannot change an action.
                if(message.path("revision").asLong(-1)==s.revision && s.seenRevision!=s.revision) {
                    save(new State(s.id,s.topic,s.relays,s.key,s.sender,s.signer,s.revision,s.enabled,s.deleted,s.operation,s.revision));
                }
                return;
            }
            if(!"remote_management_command".equals(type) || !s.sender.equals(event.pubkey)) return;
            String op=message.path("operation_id").asText(), change=message.path("change").asText();
            long expected=message.path("expected_revision").asLong(-1);
            RemoteManagement.validateCommand(s.id,op,change,expected);
            if(!Objects.equals(event.getTagValue("d"),s.topic+":command:"+op)) return;
            if(op.equals(s.operation)) { apply.apply(s); announce(s,op,"applied"); return; }
            if(s.deleted) { announce(s,op,"deleted"); return; }
            if(expected!=s.revision) { announce(s,op,"conflict"); return; }
            update(s,change,op);
        } catch(Exception ignored) { /* Fail closed; do not log secret-bearing messages. */ }
    }
    public synchronized void announceAll() {
        long now=System.currentTimeMillis()/1000;
        for(State s:states.values()) {
            try { apply.apply(s); } catch(IOException ignored) { continue; } // Retry an interrupted materialization.
            if(s.seenRevision<s.revision || now-announced.getOrDefault(s.id,0L)>=86400) announce(s,s.operation,"snapshot");
        }
    }
    private void announce(State s,String operation,String status) {
        try {
            var data=new LinkedHashMap<String,Object>(); data.put("v",1); data.put("type","remote_management_state");
            data.put("action_id",s.id); data.put("revision",s.revision); data.put("enabled",s.enabled); data.put("deleted",s.deleted);
            data.put("operation_id",operation); data.put("status",status);
            long now=System.currentTimeMillis()/1000;
            byte[] signer=decode(s.signer), key=decode(s.key);
            try {
                String author=Bip340.bytesToHex(Bip340.getPublicKey(signer));
                String content=encode(NostrTransport.encrypt(JSON.writeValueAsBytes(data),key,s.topic,author,now));
                String identifier=s.topic+("snapshot".equals(status)?":state":":ack:"+operation);
                publish.accept(s.id,NostrEvent.create(signer,RemoteManagement.KIND,List.of(List.of("t",s.topic),List.of("d",identifier),
                        List.of("expiration",Long.toString(now+RemoteManagement.RETENTION_SECONDS))),content,now));
                if("snapshot".equals(status)) announced.put(s.id,now);
            } finally { Arrays.fill(signer,(byte)0); Arrays.fill(key,(byte)0); }
        } catch(Exception ignored) { /* Persisted journal is retried when connections return. */ }
    }
    private static String encode(byte[] bytes) { return Base64.getEncoder().encodeToString(bytes); }
    private static byte[] decode(String value) { return Base64.getDecoder().decode(value); }
}
