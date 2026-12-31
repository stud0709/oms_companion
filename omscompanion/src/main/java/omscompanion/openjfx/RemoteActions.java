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
            name.setPrefColumnCount(22); name.setMaxWidth(320);
            machine.setPrefColumnCount(16); machine.setMaxWidth(220);
            timeout.setPrefColumnCount(5); timeout.setMaxWidth(90);
            TextArea arguments = new TextArea(); arguments.setPrefRowCount(2); arguments.setMaxHeight(Region.USE_PREF_SIZE);
            arguments.setPromptText("One interpreter argument per line, before the script path");
            TextArea relays = new TextArea(String.join("\n", PairingInfo.getPreferredRelays()));
            relays.setPrefRowCount(2); relays.setMaxHeight(Region.USE_PREF_SIZE); relays.setPromptText("One wss:// relay URL per line");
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
            outputLimit.setPrefColumnCount(6); outputLimit.setMaxWidth(96);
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
            GridPane form = new GridPane(); form.setHgap(10); form.setVgap(8);
            ColumnConstraints labels = new ColumnConstraints(); labels.setMinWidth(Region.USE_PREF_SIZE);
            ColumnConstraints values = new ColumnConstraints(0, 240, Double.MAX_VALUE); values.setHgrow(Priority.ALWAYS);
            ColumnConstraints secondLabels = new ColumnConstraints(); secondLabels.setMinWidth(Region.USE_PREF_SIZE);
            ColumnConstraints secondValues = new ColumnConstraints(0, 180, Double.MAX_VALUE); secondValues.setHgrow(Priority.ALWAYS);
            form.getColumnConstraints().addAll(labels, values, secondLabels, secondValues);
            form.add(fieldLabel("Script"), 0, 0); form.add(pathField(script, chooseScript), 1, 0, 3, 1);
            form.addRow(1, fieldLabel("Action name"), name, fieldLabel("Computer"), machine);
            form.add(fieldLabel("Interpreter"), 0, 2); form.add(pathField(interpreter, chooseInterpreter), 1, 2, 3, 1);
            form.add(fieldLabel("Arguments"), 0, 3); form.add(arguments, 1, 3, 3, 1);
            form.add(fieldLabel("Working directory"), 0, 4); form.add(pathField(cwd, chooseCwd), 1, 4, 3, 1);
            form.addRow(5, fieldLabel("Timeout (seconds)"), timeout, fieldLabel("OMS public key"), key);
            HBox recordProtection = new HBox(8, encryptRecords, recordKey); recordProtection.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
            form.add(recordProtection, 0, 6, 4, 1);

            GridPane network = new GridPane(); network.setHgap(10); network.setVgap(8);
            ColumnConstraints networkLabels = new ColumnConstraints(); networkLabels.setMinWidth(Region.USE_PREF_SIZE);
            ColumnConstraints networkValues = new ColumnConstraints(0, 420, Double.MAX_VALUE); networkValues.setHgrow(Priority.ALWAYS);
            network.getColumnConstraints().addAll(networkLabels, networkValues);
            resetRelays.setMinWidth(Region.USE_PREF_SIZE);
            HBox relayFields = new HBox(8, relays, resetRelays); HBox.setHgrow(relays, Priority.ALWAYS);
            network.addRow(0, fieldLabel("Nostr relays"), new VBox(5, relayFields, relayHelp));
            network.addRow(1, fieldLabel("Attachment server"), uploadServer);
            HBox outputFields = new HBox(8, outputLimit, new Label("bytes per stream")); outputFields.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
            network.addRow(2, fieldLabel("Output limit"), outputFields);
            Label outputHelp = new Label("Captures stdout/stderr. Script attachments are encrypted before upload; leave the server blank to keep files locally. Enable record encryption to protect saved output and attachment keys.");
            outputHelp.setWrapText(true); network.add(outputHelp, 0, 3, 2, 1);
            TitledPane networkSettings = new TitledPane("Nostr, output & attachments", network);
            networkSettings.setExpanded(false); networkSettings.setAnimated(false);
            Button arm = new Button("Arm encrypted snapshot");
            ListView<RemoteActionService.Action> list = new ListView<>(); list.setPrefHeight(110); list.setMinHeight(80);
            list.setCellFactory(v -> new ListCell<>() {
                @Override protected void updateItem(RemoteActionService.Action a, boolean empty) {
                    super.updateItem(a, empty); setText(empty || a == null ? null : a.name() + " — " + a.machine() + (a.enabled() ? " (armed)" : " (disabled)"));
                }
            });
            Label revokedStatus=new Label(); revokedStatus.setWrapText(true);
            revokedStatus.managedProperty().bind(revokedStatus.textProperty().isNotEmpty());
            revokedStatus.visibleProperty().bind(revokedStatus.managedProperty());
            Runnable refresh = () -> {
                var selected=list.getSelectionModel().getSelectedItem();
                long waiting=service.management().states().stream().filter(state -> state.deleted() && state.seenRevision()<state.revision()).count();
                revokedStatus.setText((selected==null?"":service.management().delivery(selected.id()))
                        +(waiting==0?"":"\nRevoked actions awaiting phone receipt: "+waiting));
                var latest=service.actions();
                if(!list.getItems().equals(latest)) {
                    list.setItems(FXCollections.observableArrayList(latest));
                    if(selected!=null) list.getItems().stream().filter(a -> a.id().equals(selected.id())).findFirst().ifPresent(a -> list.getSelectionModel().select(a));
                }
            }; refresh.run();
            var managementRefresh=new javafx.animation.Timeline(new javafx.animation.KeyFrame(javafx.util.Duration.seconds(2), e -> refresh.run()));
            managementRefresh.setCycleCount(javafx.animation.Animation.INDEFINITE); managementRefresh.play();
            stage.addEventHandler(javafx.stage.WindowEvent.WINDOW_HIDDEN,e -> managementRefresh.stop());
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
                limit.setPrefColumnCount(6); limit.setMaxWidth(96);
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
                Alert confirm = new Alert(Alert.AlertType.CONFIRMATION, "Revoke and delete " + a.name() + "? Existing phone enrollments will stop working. The deletion is synchronized to enrolled phones; an encrypted revocation record is retained for offline delivery.", ButtonType.OK, ButtonType.CANCEL);
                if (confirm.showAndWait().orElse(ButtonType.CANCEL) != ButtonType.OK) return;
                try { service.delete(a.id()); refresh.run(); } catch (Exception ex) { FxMain.handleException(ex); }
            });
            results.setOnAction(e -> ExecutionRecords.show(service));
            Label help = new Label("Arming encrypts a copy; the original script is retained. Run with this user's permissions.\nEdit and arm again to change a script. The companion and computer must remain running."); help.setWrapText(true);
            VBox box = new VBox(8, help, form, networkSettings, arm, list, revokedStatus, connectionDetails, new HBox(8, qr, toggle, delete), new HBox(8, protection, outputSettings, results)); box.setPadding(new Insets(12));
            ScrollPane scroll = new ScrollPane(box); scroll.setFitToWidth(true);
            stage.setScene(new Scene(scroll, 760, 650)); stage.setMinWidth(660); stage.setMinHeight(560);
            stage.setOnHidden(e -> instance = null); stage.show();
        });
    }
    private static Label fieldLabel(String text) {
        Label label = new Label(text); label.setMinWidth(Region.USE_PREF_SIZE); return label;
    }
    private static HBox pathField(TextField field, Button choose) {
        field.setMinWidth(0); choose.setMinWidth(Region.USE_PREF_SIZE);
        HBox row = new HBox(8, field, choose); HBox.setHgrow(field, Priority.ALWAYS); return row;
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
