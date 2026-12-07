package omscompanion.remote;

import com.fasterxml.jackson.databind.*;
import org.onemoresecret.protocol.*;
import javax.crypto.Cipher;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.*;

/** Bounded concurrent stream draining, stdout-only declarations and deferred source deletion. */
public final class ExecutionOutput {
    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    @FunctionalInterface public interface Uploader { String upload(byte[] encrypted) throws Exception; }
    public record PendingDelete(Path path, Object fileKey, long size, long modified, String hash) {
        void deleteIfUnchanged() throws IOException {
            var now = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!now.isRegularFile() || !Objects.equals(fileKey, now.fileKey()) || size != now.size() || modified != now.lastModifiedTime().toMillis()) throw new IOException("Source changed; retained");
            byte[] content;
            try(var input=Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)){content=input.readNBytes(RemoteAttachment.MAX_BYTES+1);}
            try { if(content.length!=size || !hash.equals(RemoteAttachment.sha256(content)))throw new IOException("Source changed; retained"); }
            finally {Arrays.fill(content,(byte)0);}
            Files.delete(path);
        }
    }
    public record Result(String status, String stdout, String stderr, boolean stdoutTruncated, boolean stderrTruncated,
                         List<Map<String,Object>> attachments, List<String> attachmentErrors, List<PendingDelete> pendingDeletes) {
        public static Result statusOnly(String status) { return new Result(status, "", "", false, false, List.of(), List.of(), List.of()); }
        public Map<String,Object> payload(String action, String execution) {
            var data = new LinkedHashMap<String,Object>(); data.put("type", "remote_result"); data.put("action_id", action);
            data.put("execution_id", execution); data.put("status", status); data.put("output_version", 1);
            data.put("stdout", stdout); data.put("stderr", stderr); data.put("stdout_truncated", stdoutTruncated); data.put("stderr_truncated", stderrTruncated);
            data.put("attachments", attachments); data.put("attachment_errors", attachmentErrors); return data;
        }
        public List<String> deleteSources() {
            var errors = new ArrayList<String>();
            for (var pending : pendingDeletes) try { pending.deleteIfUnchanged(); } catch (IOException ex) { errors.add("An uploaded attachment's source could not be deleted; retained."); }
            return errors;
        }
    }
    private static final class Capture {
        final ByteArrayOutputStream text = new ByteArrayOutputStream(); final List<JsonNode> declarations = new ArrayList<>();
        final List<String> errors = new ArrayList<>(); final int limit; boolean truncated;
        Capture(int limit) { this.limit = limit; }
        void line(byte[] bytes, boolean overflow, boolean stdout) {
            String line = new String(bytes, StandardCharsets.UTF_8).strip();
            if (stdout && line.startsWith("$$")) {
                try {
                    if (overflow || !line.endsWith("$$") || line.length() < 5) throw new IOException();
                    if (declarations.size() >= RemoteAttachment.MAX_COUNT) throw new IOException();
                    JsonNode declaration = JSON.readTree(line.substring(2, line.length()-2));
                    if (!declaration.isObject() || !declaration.path("attachment").isTextual()) throw new IOException();
                    declarations.add(declaration);
                } catch (Exception ex) { if (errors.size() < 4) errors.add("Invalid or excess attachment declaration (maximum 4)."); }
                return; // Local paths and malformed declarations never enter the response text.
            }
            int remaining = Math.max(0, limit - text.size()); int count = Math.min(remaining, bytes.length);
            text.write(bytes, 0, count); if (text.size() < limit) text.write('\n');
            if (overflow || count < bytes.length) truncated = true;
        }
        String text() {
            String value=text.toString(StandardCharsets.UTF_8);
            while(value.getBytes(StandardCharsets.UTF_8).length>limit) { value=value.substring(0,value.length()-1); truncated=true; }
            return value;
        }
    }
    private static Capture drain(InputStream input, int limit, boolean stdout) throws IOException {
        var capture = new Capture(limit); var line = new ByteArrayOutputStream(); boolean overflow = false;
        try (input) {
            byte[] buffer = new byte[4096]; int count;
            while ((count = input.read(buffer)) != -1) for (int i=0; i<count; i++) {
                if (buffer[i] == '\n') { capture.line(line.toByteArray(), overflow, stdout); line.reset(); overflow=false; }
                else if (line.size() < 16384) line.write(buffer[i]); else overflow = true;
            }
            if (line.size() > 0 || overflow) capture.line(line.toByteArray(), overflow, stdout);
        }
        return capture;
    }
    public static Result run(ProcessBuilder builder, int timeout, int limit, String execution, Path cwd, Set<Path> protectedPaths, Uploader uploader) throws Exception {
        Process process = builder.start();
        ExecutorService drains = Executors.newFixedThreadPool(2, task -> { Thread thread=new Thread(task,"remote-output"); thread.setDaemon(true); return thread; });
        Future<Capture> stdout = drains.submit(() -> drain(process.getInputStream(), limit, true));
        Future<Capture> stderr = drains.submit(() -> drain(process.getErrorStream(), limit, false));
        String status;
        try {
            process.getOutputStream().close();
            if (!process.waitFor(timeout, TimeUnit.SECONDS)) { kill(process); status="timed_out"; }
            else status="exit:"+process.exitValue();
            Capture out, err;
            try { out=stdout.get(5, TimeUnit.SECONDS); err=stderr.get(5, TimeUnit.SECONDS); }
            catch (TimeoutException ex) { process.getInputStream().close(); process.getErrorStream().close(); return new Result(status,"","",true,true,List.of(),List.of("Output pipes remained open after the script ended."),List.of()); }
            return collect(status, out, err, execution, cwd, protectedPaths, uploader);
        } finally { if (process.isAlive()) kill(process); drains.shutdownNow(); }
    }
    private static void kill(Process process) throws InterruptedException {
        process.descendants().forEach(ProcessHandle::destroyForcibly); process.destroyForcibly(); process.waitFor(5,TimeUnit.SECONDS);
    }
    private static Result collect(String status, Capture out, Capture err, String execution, Path cwd, Set<Path> protectedPaths, Uploader uploader) {
        var attachments = new ArrayList<Map<String,Object>>(); var errors = new ArrayList<>(out.errors); var deletes = new ArrayList<PendingDelete>();
        var handled = new HashSet<Path>();
        for (JsonNode declaration : out.declarations) {
            byte[] plain=null, key=null;
            try {
                if (uploader == null) throw new IOException("No upload server");
                Path path = cwd.resolve(declaration.path("attachment").asText()).toAbsolutePath().normalize();
                Path actual = path.toRealPath();
                if (!handled.add(actual)) throw new IOException("Duplicate attachment source");
                for(Path protectedPath:protectedPaths) {
                    Path resolved=Files.exists(protectedPath) ? protectedPath.toRealPath() : protectedPath.toAbsolutePath().normalize();
                    if(actual.startsWith(resolved))throw new IOException("Protected source");
                }
                var attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (!attributes.isRegularFile() || attributes.size() > RemoteAttachment.MAX_BYTES) throw new IOException("Invalid attachment file");
                if (declaration.has("delete") && !declaration.get("delete").isBoolean()) throw new IOException("Invalid delete option");
                if ((declaration.has("name") && !declaration.get("name").isTextual()) || (declaration.has("mimetype") && !declaration.get("mimetype").isTextual())) throw new IOException("Invalid attachment metadata");
                String name = RemoteAttachment.name(declaration.has("name") ? declaration.path("name").asText() : path.getFileName().toString());
                String mime = RemoteAttachment.mime(declaration.path("mimetype").asText("application/octet-stream").toLowerCase(Locale.ROOT));
                try (InputStream input=Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) { plain=input.readNBytes(RemoteAttachment.MAX_BYTES+1); }
                if (plain.length > RemoteAttachment.MAX_BYTES || plain.length != attributes.size()) throw new IOException("Attachment changed");
                String id=UUID.randomUUID().toString(); key=OmsProtocol.random(32); byte[] nonce=OmsProtocol.random(12);
                byte[] encrypted=RemoteAttachment.crypt(Cipher.ENCRYPT_MODE,plain,key,nonce,execution,id,name,mime,plain.length);
                String url=uploader.upload(encrypted); RemoteAttachment.url(url);
                var manifest=new LinkedHashMap<String,Object>();
                manifest.put("id",id); manifest.put("name",name); manifest.put("mimetype",mime); manifest.put("size",plain.length);
                manifest.put("url",url); manifest.put("sha256",RemoteAttachment.sha256(encrypted)); manifest.put("key",Base64.getEncoder().encodeToString(key));
                manifest.put("nonce",Base64.getEncoder().encodeToString(nonce)); manifest.put("algorithm","aes-256-gcm-v1");
                attachments.add(manifest);
                if(JSON.writeValueAsBytes(attachments).length>6500) { attachments.remove(attachments.size()-1); throw new IOException("Attachment manifest exceeds result limit"); }
                if (declaration.path("delete").asBoolean(false)) deletes.add(new PendingDelete(path,attributes.fileKey(),attributes.size(),attributes.lastModifiedTime().toMillis(),RemoteAttachment.sha256(plain)));
            } catch (Exception ex) { if(errors.size()<8) errors.add(uploader==null ? "Attachment retained: configure a Blossom upload server for this job." : "Attachment could not be uploaded; source retained."); }
            finally { if(plain!=null) Arrays.fill(plain,(byte)0); if(key!=null) Arrays.fill(key,(byte)0); }
        }
        return new Result(status,out.text(),err.text(),out.truncated,err.truncated,attachments,errors,deletes);
    }
}
