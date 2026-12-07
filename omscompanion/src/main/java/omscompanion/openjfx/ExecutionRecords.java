package omscompanion.openjfx;

import javafx.application.Platform;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.collections.FXCollections;
import javafx.geometry.Insets;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.stage.Stage;
import omscompanion.ClipboardUtil;
import omscompanion.FxMain;
import omscompanion.crypto.KeyRequest;
import omscompanion.crypto.KeyRequestPairing;
import omscompanion.crypto.PairingInfo;
import omscompanion.remote.RemoteActionService;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.Base64;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Protected records are authenticated and decrypted in memory, never to a plaintext file. */
public final class ExecutionRecords {
    private static Stage instance;
    private static final SimpleBooleanProperty busy = new SimpleBooleanProperty(false);
    private ExecutionRecords() {}
    @FunctionalInterface private interface Decryptor { void decrypt(OutputStream output, byte[] reply) throws Exception; }

    public static void show(RemoteActionService service) {
        try {
            if (instance != null) { instance.toFront(); return; }
            Stage stage = new Stage(); stage.setTitle("Execution results");
            ListView<RemoteActionService.ExecutionRecord> list = new ListView<>(FXCollections.observableArrayList(service.recentRecords()));
            list.setPlaceholder(new Label("No execution records")); list.setPrefHeight(180);
            list.setCellFactory(view -> new ListCell<>() {
                @Override protected void updateItem(RemoteActionService.ExecutionRecord record, boolean empty) {
                    super.updateItem(record, empty);
                    setText(empty || record == null ? null : Instant.ofEpochMilli(record.modified()) + " — "
                            + record.path().getFileName() + (record.encrypted() ? " (encrypted)" : ""));
                }
            });
            TextArea output = new TextArea(); output.setEditable(false); output.setWrapText(true); output.setPrefRowCount(12);
            Button open = new Button("Decrypt and show"), refresh = new Button("Refresh");
            open.disableProperty().bind(list.getSelectionModel().selectedItemProperty().isNull().or(busy));
            // A late response must not populate a different selected record or a closed window.
            Object[] activeRequest = {null};
            list.getSelectionModel().selectedItemProperty().addListener((observable, old, record) -> {
                activeRequest[0] = null; output.clear();
                if (record == null) return;
                open.setText(record.encrypted() ? "Decrypt and show" : "Show");
                if (record.encrypted()) output.setText("Encrypted record. Choose Decrypt and show, then approve the request in OneMoreSecret.");
                else try { output.setText(Files.readString(record.path())); } catch (Exception ex) { FxMain.handleException(ex); }
            });
            refresh.setOnAction(event -> {
                try { list.setItems(FXCollections.observableArrayList(service.recentRecords())); }
                catch (Exception ex) { FxMain.handleException(ex); }
            });
            open.setOnAction(event -> {
                var record = list.getSelectionModel().getSelectedItem();
                if (record == null) return;
                if (!record.encrypted()) {
                    try { output.setText(Files.readString(record.path())); } catch (Exception ex) { FxMain.handleException(ex); }
                    return;
                }
                Object request = new Object(); activeRequest[0] = request;
                busy.set(true);
                output.setText("Waiting for OneMoreSecret approval…");
                Consumer<String> complete = text -> Platform.runLater(() -> {
                    busy.set(false);
                    if (stage.isShowing() && activeRequest[0] == request && list.getSelectionModel().getSelectedItem() == record) {
                        output.setText(text); activeRequest[0] = null;
                    }
                });
                Thread worker = new Thread(() -> requestDecryption(record, complete), "decrypt-execution-record");
                worker.setDaemon(true); worker.start();
            });
            VBox box = new VBox(10, list, new HBox(8, open, refresh), output); box.setPadding(new Insets(12)); VBox.setVgrow(output, Priority.ALWAYS);
            stage.setScene(new Scene(box, 820, 560));
            stage.setOnHidden(event -> { activeRequest[0] = null; output.clear(); instance = null; });
            instance = stage;
            stage.show(); list.getSelectionModel().selectFirst();
        } catch (Exception ex) { FxMain.handleException(ex); }
    }

    private static void requestDecryption(RemoteActionService.ExecutionRecord record, Consumer<String> complete) {
        AtomicBoolean clipboardSuspended = new AtomicBoolean();
        try {
            var pairing = PairingInfo.getInstance();
            if (pairing != null && pairing.isPaired()) {
                var request = new KeyRequestPairing(record.path().toFile());
                pairing.sendMessage(request.getMessage(), reply -> display(request::onReply, reply, complete));
            } else {
                var request = new KeyRequest(record.path().toFile());
                ClipboardUtil.suspendClipboardCheck(); clipboardSuspended.set(true);
                QRFrame.showForMessage(request.getMessage(), false, true, "Decrypt execution record",
                        "Scan with OneMoreSecret, approve decryption, then enter the response.", response -> {
                            try {
                                ClipboardUtil.set("");
                                if (response == null || response.isBlank()) complete.accept("Decryption cancelled.");
                                else display(request::onReply, Base64.getDecoder().decode(response.trim()), complete);
                            } catch (Exception ex) { complete.accept("Could not decrypt record. Check the response and try again."); }
                            finally { ClipboardUtil.resumeClipboardCheck(); }
                        });
            }
        } catch (Exception ex) {
            if (clipboardSuspended.get()) ClipboardUtil.resumeClipboardCheck();
            complete.accept("Could not request decryption. Check the connection or record and try again.");
        }
    }
    private static void display(Decryptor decryptor, byte[] reply, Consumer<String> complete) {
        if (reply == null || reply.length == 0) { complete.accept("Decryption cancelled or no response received."); return; }
        // Publish plaintext only after onReply has authenticated the entire OMS file.
        try (var output = new ByteArrayOutputStream() {
            @Override public void close() { Arrays.fill(buf, (byte) 0); reset(); }
        }) {
            decryptor.decrypt(output, reply);
            complete.accept(output.toString(StandardCharsets.UTF_8));
        } catch (Exception ex) { complete.accept("Could not decrypt record. Check the response and try again."); }
    }
}
