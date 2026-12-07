package omscompanion.remote;

import com.fasterxml.jackson.databind.*;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import org.onemoresecret.protocol.*;
import omscompanion.nostr.*;
import javax.crypto.Cipher;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static org.junit.Assert.*;

public class ExecutionOutputTest {
    @Rule public TemporaryFolder temp=new TemporaryFolder();
    static final ObjectMapper JSON=new ObjectMapper();
    static final String EXECUTION="11111111-1111-4111-8111-111111111111";
    public static class Emitter {
        public static void main(String[] args) throws Exception {
            if(args[0].equals("timeout")){System.out.println("started");System.out.flush();Thread.sleep(10000);return;}
            String text=new String(Base64.getDecoder().decode(args[0]),StandardCharsets.UTF_8);
            if(args.length>1 && args[1].equals("flood"))for(int i=0;i<20000;i++){System.out.println("ordinary output padding");System.err.println("error padding");}
            System.out.print(text); System.err.println("diagnostic");
        }
    }
    private ProcessBuilder process(String text,String... options) {
        String java=Path.of(System.getProperty("java.home"),"bin",System.getProperty("os.name").toLowerCase().contains("win")?"java.exe":"java").toString();
        var command=new ArrayList<>(List.of(java,"-cp",System.getProperty("java.class.path"),Emitter.class.getName(),Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8))));
        command.addAll(List.of(options)); return new ProcessBuilder(command);
    }
    private String declaration(Path file,String name,boolean delete) throws Exception {
        return "$$"+JSON.writeValueAsString(Map.of("attachment",file.toString(),"name",name,"mimetype","image/jpeg","delete",delete))+"$$\n";
    }
    private ExecutionOutput.Result run(String text,ExecutionOutput.Uploader uploader,String... options) throws Exception {
        return ExecutionOutput.run(process(text,options),5,2048,EXECUTION,temp.getRoot().toPath(),Set.of(),uploader);
    }
    private byte[] decrypt(Map<String,Object> manifest,byte[] encrypted) throws Exception {
        return RemoteAttachment.crypt(Cipher.DECRYPT_MODE,encrypted,Base64.getDecoder().decode(manifest.get("key").toString()),
                Base64.getDecoder().decode(manifest.get("nonce").toString()),EXECUTION,manifest.get("id").toString(),manifest.get("name").toString(),
                manifest.get("mimetype").toString(),((Number)manifest.get("size")).longValue());
    }
    @Test public void capturesBothStreamsAndMultipleEncryptedAttachmentsWithoutExposingPaths() throws Exception {
        Path first=temp.newFile("photo 1.jpg").toPath(), second=temp.newFile("photo 2.jpg").toPath();
        Files.writeString(first,"camera one");Files.writeString(second,"camera two"); var blobs=new ArrayList<byte[]>();
        var result=run("before\n"+declaration(first,"Front door.jpg",true)+declaration(second,"Back door.jpg",false)+"after\n",blob->{blobs.add(blob);return "https://files.example/"+RemoteAttachment.sha256(blob)+".bin";});
        assertEquals("exit:0",result.status());assertEquals("before\nafter\n",result.stdout());assertTrue(result.stderr().contains("diagnostic"));
        assertEquals(2,result.attachments().size());assertTrue(result.attachmentErrors().isEmpty());
        assertEquals("camera one",new String(decrypt(result.attachments().get(0),blobs.get(0)),StandardCharsets.UTF_8));
        assertEquals("camera two",new String(decrypt(result.attachments().get(1),blobs.get(1)),StandardCharsets.UTF_8));
        String json=JSON.writeValueAsString(result.payload("action",EXECUTION)); assertFalse(json.contains(first.toString())); assertFalse(json.contains("attachment\":"));
        assertNotEquals(result.attachments().get(0).get("key"),result.attachments().get(1).get("key"));
        assertTrue(Files.exists(first));assertTrue(result.deleteSources().isEmpty());assertFalse(Files.exists(first));assertTrue(Files.exists(second));
    }
    @Test public void missingServerFailedUploadAndChangedSourceNeverDeleteOriginals() throws Exception {
        Path file=temp.newFile("retain.jpg").toPath();Files.writeString(file,"original");String text=declaration(file,"Name.jpg",true);
        var missing=run(text,null);assertTrue(missing.attachments().isEmpty());assertFalse(missing.attachmentErrors().isEmpty());assertTrue(missing.deleteSources().isEmpty());
        var failed=run(text,blob->{throw new IOException("sensitive local path");});assertTrue(failed.attachments().isEmpty());assertTrue(Files.exists(file));assertFalse(failed.attachmentErrors().toString().contains("sensitive"));
        var uploaded=run(text,blob->"https://files.example/blob.bin");Files.writeString(file,"changed");
        assertFalse(uploaded.deleteSources().isEmpty());assertEquals("changed",Files.readString(file));
    }
    @Test public void floodsAreDrainedAndDeclarationsStillWorkAfterTextIsTruncated() throws Exception {
        Path file=temp.newFile("flood.jpg").toPath();Files.writeString(file,"data");
        var result=run(declaration(file,"Flood.jpg",false),blob->"https://files.example/blob.bin","flood");
        assertEquals("exit:0",result.status());assertTrue(result.stdoutTruncated());assertTrue(result.stderrTruncated());
        assertTrue(result.stdout().getBytes(StandardCharsets.UTF_8).length<=2048);assertEquals(1,result.attachments().size());
    }
    @Test public void malformedAndOversizedDeclarationsAreRedactedAndProtectedSourcesRefused() throws Exception {
        Path file=temp.newFile("protected.jpg").toPath();Files.writeString(file,"data");
        var result=ExecutionOutput.run(process("$${broken}$$\n"+declaration(file,"Bad.jpg",true)+"$$"+"x".repeat(20000)+"$$\n"),5,2048,
                EXECUTION,temp.getRoot().toPath(),Set.of(temp.getRoot().toPath()),blob-> {fail("Must not upload protected source");return "";});
        assertTrue(result.attachments().isEmpty());assertEquals("",result.stdout());assertFalse(result.attachmentErrors().isEmpty());assertTrue(Files.exists(file));
        assertEquals("literal $${not a declaration}$$\n",run("literal $${not a declaration}$$\n",null).stdout());
    }
    @Test public void timeoutStillCapturesOutputAndTerminatesProcess() throws Exception {
        var builder=process("");var command=new ArrayList<>(builder.command());command.set(command.size()-1,"timeout");builder.command(command);
        var result=ExecutionOutput.run(builder,1,2048,EXECUTION,temp.getRoot().toPath(),Set.of(),null);
        assertEquals("timed_out",result.status());assertTrue(result.stdout().contains("started"));
    }
    @Test public void sharedAttachmentEncryptionMatchesIndependentNodeFixtureAndBindsMetadata() throws Exception {
        Path fixture=Path.of(System.getProperty("oms.fixtures")).resolveSibling("remote-attachment-v1.json");var json=JSON.readTree(Files.readAllBytes(fixture));var a=json.path("attachment");
        byte[] plain=Base64.getDecoder().decode(json.path("plain").asText()),key=Base64.getDecoder().decode(a.path("key").asText()),nonce=Base64.getDecoder().decode(a.path("nonce").asText());
        byte[] encrypted=RemoteAttachment.crypt(Cipher.ENCRYPT_MODE,plain,key,nonce,EXECUTION,a.path("id").asText(),a.path("name").asText(),a.path("mimetype").asText(),plain.length);
        assertArrayEquals(Base64.getDecoder().decode(json.path("encrypted").asText()),encrypted);assertEquals(a.path("sha256").asText(),RemoteAttachment.sha256(encrypted));
        assertThrows(Exception.class,()->RemoteAttachment.crypt(Cipher.DECRYPT_MODE,encrypted,key,nonce,EXECUTION,a.path("id").asText(),"Changed.jpg","image/jpeg",plain.length));
        assertThrows(IllegalArgumentException.class,()->RemoteAttachment.name("../photo.jpg"));assertThrows(IllegalArgumentException.class,()->RemoteAttachment.url("http://files.example/a"));
    }
    @Test public void blossomRequiresDescriptorAndDownloadVerificationAndUsesScopedAuthorization() throws Exception {
        byte[] blob={1,2,3,4};String hash=RemoteAttachment.sha256(blob);String url="https://files.example/"+hash+".bin";var requests=new ArrayList<java.net.http.HttpRequest>();
        var uploader=new BlossomUploader((request,limit)->{
            requests.add(request);
            if(request.method().equals("GET"))return new BlossomUploader.Response(200,blob);
            String token=request.headers().firstValue("Authorization").orElseThrow().substring(6);
            var event=JSON.readValue(Base64.getUrlDecoder().decode(token),NostrEvent.class);assertTrue(event.verify());assertEquals(24242,event.kind);
            assertEquals("files.example",event.getTagValue("server"));assertEquals(hash,event.getTagValue("x"));assertEquals("upload",event.getTagValue("t"));
            assertEquals("application/octet-stream",request.headers().firstValue("Content-Type").orElseThrow());
            return new BlossomUploader.Response(201,JSON.writeValueAsBytes(Map.of("url",url,"sha256",hash,"size",blob.length)));
        });
        assertEquals(url,uploader.upload("https://files.example",blob,Bip340.generatePrivateKey()));assertEquals(2,requests.size());
        assertThrows(IOException.class,()->new BlossomUploader((request,limit)->new BlossomUploader.Response(403,new byte[0])).upload("https://files.example",blob,Bip340.generatePrivateKey()));
        assertThrows(Exception.class,()->new BlossomUploader((request,limit)->new BlossomUploader.Response(200,JSON.writeValueAsBytes(Map.of("url",url,"sha256","bad","size",4)))).upload("https://files.example",blob,Bip340.generatePrivateKey()));
        assertThrows(Exception.class,()->new BlossomUploader((request,limit)->request.method().equals("GET")?new BlossomUploader.Response(200,new byte[]{9}):new BlossomUploader.Response(201,JSON.writeValueAsBytes(Map.of("url",url,"sha256",hash,"size",4)))).upload("https://files.example",blob,Bip340.generatePrivateKey()));
    }
}
