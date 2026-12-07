package omscompanion.openjfx;

import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.geometry.Insets;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.stage.*;
import omscompanion.*;
import omscompanion.crypto.PairingInfo;
import omscompanion.crypto.RSAUtils;
import omscompanion.remote.RemoteActionService;
import omscompanion.remote.BlossomUploader;

import java.net.InetAddress;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.security.interfaces.RSAPublicKey;

public final class RemoteActions {
    private static Stage instance;
    private RemoteActions() {}
    public static void show(RemoteActionService service) {
        Platform.runLater(() -> {
            if (instance != null) { instance.toFront(); return; }
            Stage stage = new Stage(); instance = stage; stage.setTitle("Remote execution");
            TextField script = new TextField(), name = new TextField(), interpreter = new TextField(), cwd = new TextField(System.getProperty("user.dir"));
            TextField machine = new TextField("This computer"), timeout = new TextField("60");
            try { machine.setText(InetAddress.getLocalHost().getHostName()); } catch (Exception ignored) {}
            TextArea arguments = new TextArea(); arguments.setPrefRowCount(3); arguments.setPromptText("One interpreter argument per line, before the script path");
            TextArea relays = new TextArea(String.join("\n", PairingInfo.getPreferredRelays()));
            relays.setPrefRowCount(3); relays.setPromptText("One wss:// relay URL per line");
            Button resetRelays = new Button("Reset defaults");
            resetRelays.setOnAction(e -> relays.setText(String.join("\n", PairingInfo.DEFAULT_RELAYS)));
            Label relayHelp = new Label("Saved with this action and its enrollment QR. Changing this form applies to newly armed actions.");
            relayHelp.setWrapText(true);
            ChoiceBox<RSAPublicKeyItem> key = new ChoiceBox<>();
            try { FxMain.initChoiceBox(key, Main.getDefaultKeyAlias()); } catch (Exception ex) { FxMain.handleException(ex); }
            CheckBox encryptRecords = new CheckBox("Encrypt execution records");
            ChoiceBox<RSAPublicKeyItem> recordKey = new ChoiceBox<>(key.getItems());
            recordKey.setValue(key.getValue()); recordKey.disableProperty().bind(encryptRecords.selectedProperty().not());
            TextField uploadServer=new TextField(BlossomUploader.DEFAULT_SERVER), outputLimit=new TextField("2048");
            uploadServer.setPromptText("https://your-blossom-server.example (optional)");
            Button chooseScript = new Button("Choose script"), chooseInterpreter = new Button("Choose interpreter"), chooseCwd = new Button("Choose folder");
            chooseScript.setOnAction(e -> {
                FileChooser chooser = new FileChooser(); chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("Scripts", "*.cmd", "*.ps1", "*.sh"));
                var file = chooser.showOpenDialog(stage); if (file == null) return;
                script.setText(file.getAbsolutePath()); name.setText(file.getName());
                String lower = file.getName().toLowerCase();
                if (lower.endsWith(".cmd")) { interpreter.setText(System.getenv().getOrDefault("ComSpec", "C:\\Windows\\System32\\cmd.exe")); arguments.setText("/d\n/c"); }
                else if (lower.endsWith(".ps1")) { interpreter.setText("C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe"); arguments.setText("-NoProfile\n-NonInteractive\n-File"); }
                else { interpreter.setText("/bin/sh"); arguments.setText(""); }
            });
            chooseInterpreter.setOnAction(e -> { var file = new FileChooser().showOpenDialog(stage); if (file != null) interpreter.setText(file.getAbsolutePath()); });
            chooseCwd.setOnAction(e -> { var file = new DirectoryChooser().showDialog(stage); if (file != null) cwd.setText(file.getAbsolutePath()); });
            GridPane form = new GridPane(); form.setHgap(8); form.setVgap(8);
            form.addRow(0, new Label("Script"), script, chooseScript); form.addRow(1, new Label("Action name"), name);
            form.addRow(2, new Label("Computer"), machine); form.addRow(3, new Label("Interpreter"), interpreter, chooseInterpreter);
            form.addRow(4, new Label("Arguments"), arguments); form.addRow(5, new Label("Working directory"), cwd, chooseCwd);
            form.addRow(6, new Label("Timeout (seconds)"), timeout); form.addRow(7, new Label("OMS public key"), key);
            form.addRow(8, new Label("Nostr relays"), new VBox(6, relays, resetRelays, relayHelp));
            form.addRow(9, encryptRecords, recordKey);
            form.addRow(10,new Label("Attachment upload server"),uploadServer);
            form.addRow(11,new Label("Output bytes per stream"),outputLimit);
            Label outputHelp=new Label("Captures UTF-8 stdout/stderr. Attachment declarations go on separate stdout lines.\nOnly encrypted files are uploaded. An empty server retains attachments locally. Enable record encryption to protect saved output and attachment keys."); outputHelp.setWrapText(true);
            form.addRow(12,new Label("Output"),outputHelp);
            GridPane.setHgrow(script, Priority.ALWAYS); script.setPrefColumnCount(38);
            Button arm = new Button("Arm encrypted snapshot");
            ListView<RemoteActionService.Action> list = new ListView<>(); list.setPrefHeight(150);
            list.setCellFactory(v -> new ListCell<>() {
                @Override protected void updateItem(RemoteActionService.Action a, boolean empty) {
                    super.updateItem(a, empty); setText(empty || a == null ? null : a.name() + " — " + a.machine() + (a.enabled() ? " (armed)" : " (disabled)"));
                }
            });
            Runnable refresh = () -> list.setItems(FXCollections.observableArrayList(service.actions())); refresh.run();
            TextArea selectedConnection = new TextArea("Select an armed action to view its saved Nostr connection.");
            selectedConnection.setEditable(false); selectedConnection.setPrefRowCount(4); selectedConnection.setWrapText(true);
            list.getSelectionModel().selectedItemProperty().addListener((observable, previous, selected) -> {
                selectedConnection.setText(selected == null ? "Select an armed action to view its saved Nostr connection."
                        : "Topic: " + selected.topic() + "\nRelays:\n" + String.join("\n", selected.relays()));
            });
            TitledPane connectionDetails = new TitledPane("Selected action's Nostr connection", selectedConnection);
            connectionDetails.setExpanded(false);
            arm.setOnAction(e -> {
                try {
                    Path scriptPath = Path.of(script.getText()), executable = Path.of(interpreter.getText()), directory = Path.of(cwd.getText());
                    var publicKey = key.getValue().publicKey;
                    var recordPublicKey = encryptRecords.isSelected() ? recordKey.getValue().publicKey : null;
                    var args = Arrays.stream(arguments.getText().split("\\R")).filter(s -> !s.isEmpty()).toList();
                    var actionRelays = Arrays.stream(relays.getText().split("[,;\\s]+"))
                            .map(String::trim).filter(s -> !s.isEmpty()).distinct().toList();
                    if (actionRelays.isEmpty()) throw new IllegalArgumentException("Enter at least one wss:// Nostr relay URL.");
                    int seconds = Integer.parseInt(timeout.getText()); String actionName = name.getText(), host = machine.getText();
                    String server=uploadServer.getText(); int outputBytes=Integer.parseInt(outputLimit.getText());
                    arm.setDisable(true);
                    Thread worker = new Thread(() -> {
                        try {
                            var armed = service.arm(scriptPath, actionName, host, executable, args, directory, seconds, actionRelays, publicKey, recordPublicKey,server,outputBytes);
                            Platform.runLater(() -> { refresh.run(); list.getSelectionModel().select(armed.action()); showQr(service, armed.action()); });
                        } catch (Exception ex) { FxMain.handleException(ex); }
                        finally { Platform.runLater(() -> arm.setDisable(false)); }
                    }, "arm-remote-action"); worker.setDaemon(true); worker.start();
                } catch (Exception ex) { FxMain.handleException(ex); }
            });
            Button qr = new Button("Enrollment QR"), toggle = new Button("Enable / disable"), delete = new Button("Delete / revoke"), results = new Button("Execution results");
            Button protection = new Button("Record protection");
            protection.disableProperty().bind(list.getSelectionModel().selectedItemProperty().isNull());
            protection.setOnAction(e -> editRecordProtection(service, list.getSelectionModel().getSelectedItem(), key, refresh));
            Button outputSettings=new Button("Output & attachments");
            outputSettings.disableProperty().bind(list.getSelectionModel().selectedItemProperty().isNull());
            outputSettings.setOnAction(e -> {
                var action=list.getSelectionModel().getSelectedItem();
                Dialog<ButtonType> dialog=new Dialog<>(); dialog.initOwner(stage); dialog.setTitle("Output & attachments — "+action.name());
                TextField server=new TextField(action.uploadServer()==null?"":action.uploadServer());
                TextField limit=new TextField(Integer.toString(action.outputLimit()==0?2048:action.outputLimit()));
                Label helpText=new Label("Blossom server origin (HTTPS). Blank disables uploads.\nOutput limit: 1–8192 bytes per stream; relay message limits may truncate it further.\nApplies to future executions, without reenrollment. Server retention follows its policy."); helpText.setWrapText(true);
                dialog.getDialogPane().setContent(new VBox(8,helpText,server,new Label("Output bytes per stream"),limit));
                dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK,ButtonType.CANCEL);
                if(dialog.showAndWait().orElse(ButtonType.CANCEL)==ButtonType.OK) try {
                    service.setOutputPolicy(action.id(),server.getText(),Integer.parseInt(limit.getText())); refresh.run();
                } catch(Exception ex) { FxMain.handleException(ex); }
            });
            qr.setOnAction(e -> { if (list.getSelectionModel().getSelectedItem() != null) showQr(service, list.getSelectionModel().getSelectedItem()); });
            toggle.setOnAction(e -> { var a = list.getSelectionModel().getSelectedItem(); if (a == null) return; try { service.setEnabled(a.id(), !a.enabled()); refresh.run(); } catch (Exception ex) { FxMain.handleException(ex); } });
            delete.setOnAction(e -> {
                var a = list.getSelectionModel().getSelectedItem(); if (a == null) return;
                Alert confirm = new Alert(Alert.AlertType.CONFIRMATION, "Revoke and delete " + a.name() + "? Existing phone enrollments will stop working.", ButtonType.OK, ButtonType.CANCEL);
                if (confirm.showAndWait().orElse(ButtonType.CANCEL) != ButtonType.OK) return;
                try { service.delete(a.id()); refresh.run(); } catch (Exception ex) { FxMain.handleException(ex); }
            });
            results.setOnAction(e -> ExecutionRecords.show(service));
            Label help = new Label("Arming encrypts a copy; the original script is retained. Run with this user's permissions.\nEdit and arm again to change a script. The companion and computer must remain running."); help.setWrapText(true);
            VBox box = new VBox(10, help, form, arm, list, connectionDetails, new HBox(8, qr, toggle, delete), new HBox(8, protection, outputSettings, results)); box.setPadding(new Insets(16));
            ScrollPane scroll = new ScrollPane(box); scroll.setFitToWidth(true);
            stage.setScene(new Scene(scroll, 780, 850)); stage.setOnHidden(e -> instance = null); stage.show();
        });
    }
    private static void showQr(RemoteActionService service, RemoteActionService.Action action) {
        try { QRFrame.showForMessage(service.enrollment(action.id()), false, false, "Enroll remote action", action.name() + " on " + action.machine(), null); }
        catch (Exception ex) { FxMain.handleException(ex); }
    }
    private record RecordKeyChoice(String name, RSAPublicKey publicKey) {
        @Override public String toString() { return name; }
    }
    private static void editRecordProtection(RemoteActionService service, RemoteActionService.Action action,
                                             ChoiceBox<RSAPublicKeyItem> keys, Runnable refresh) {
        try {
            Dialog<ButtonType> dialog = new Dialog<>(); dialog.initOwner(instance); dialog.setTitle("Record protection — " + action.name());
            CheckBox encrypt = new CheckBox("Encrypt execution records");
            ChoiceBox<RecordKeyChoice> choice = new ChoiceBox<>();
            keys.getItems().forEach(item -> choice.getItems().add(new RecordKeyChoice(item.toString(), item.publicKey)));
            choice.getSelectionModel().selectFirst();
            if (action.recordPublicKey() != null) {
                var storedKey = RSAUtils.getFromX509(Base64.getDecoder().decode(action.recordPublicKey()));
                var selected = choice.getItems().stream().filter(item -> Arrays.equals(item.publicKey.getEncoded(), storedKey.getEncoded())).findFirst().orElse(null);
                if (selected == null) {
                    selected = new RecordKeyChoice("Saved key (" + Main.byteArrayToHex(RSAUtils.getFingerprint(storedKey)) + ")", storedKey);
                    choice.getItems().add(selected);
                }
                choice.setValue(selected); encrypt.setSelected(true);
            }
            choice.disableProperty().bind(encrypt.selectedProperty().not());
            Label help = new Label("Applies to future executions. Existing records keep their current protection.\nEncrypted records require approval in OneMoreSecret before viewing."); help.setWrapText(true);
            dialog.getDialogPane().setContent(new VBox(10, encrypt, choice, help));
            dialog.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
            dialog.getDialogPane().lookupButton(ButtonType.OK).disableProperty().bind(encrypt.selectedProperty().and(choice.valueProperty().isNull()));
            if (dialog.showAndWait().orElse(ButtonType.CANCEL) == ButtonType.OK) {
                service.setRecordPublicKey(action.id(), encrypt.isSelected() ? choice.getValue().publicKey : null); refresh.run();
            }
        } catch (Exception ex) { FxMain.handleException(ex); }
    }
}
