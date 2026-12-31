# omsCompanion v1.2

Run a preconfigured script from OneMoreSecret, return its output and attachments to the phone, or encrypt a file from the command line.

## Upgrade

Use Java 17 or newer. Replace the JAR and, on Windows, update `oms.cmd` alongside it. Keep your existing working directory, public keys and settings. Update [OneMoreSecret](https://github.com/stud0709/OneMoreSecret) to 1.2 and recreate temporary Nostr pairings. Their new 12-hour lifetime starts when the phone accepts the pairing and does not reset with activity.

## Remote execution

- From the tray menu, choose **Remote execution**. Select a trusted script, interpreter, working directory, timeout and OMS public key. **Arm encrypted snapshot** saves a copy and retains the original script. Arm and enroll a new snapshot when changing the script.
- Scan the enrollment QR with OneMoreSecret and assign an action PIN. The computer must be awake and omsCompanion running. Scripts run with your account's permissions. Start with a harmless test.
- Enable, disable or revoke actions on either device. Revocation affects all enrolled copies of that action. Disabling or revoking an action does not stop work already accepted. Remote enrollment is independent of temporary Nostr pairing.
- Use **Execution results** to inspect saved results. Choose **Encrypt execution records** when arming or **Record protection** on an existing job to protect future records with a public key. Without it, saved output and attachment keys are readable in local records. Existing records keep their original protection.

## Output and attachments

The companion captures up to 2,048 bytes per stream by default. A script can also declare up to four attachments of up to 10 MiB each. New jobs default to the public Blossom server `https://nostr.download`. Files are encrypted before upload. Choose another server or clear the server field to prevent uploads. The phone fetches attachments only when requested.

The [remote execution guide](https://github.com/stud0709/oms_companion/wiki/Remote-Execution) includes a PowerShell test script and the attachment declaration format.

## Command-line file encryption

Encrypt a file with an imported public key without starting the desktop interface.

```text
java -jar omscompanion.jar encrypt --key "My key" "report.pdf"
```

This writes `report.pdf.oms` and leaves the original intact. The default key directory is `./public`. Run `java -jar omscompanion.jar --help` for output and key directory options.

## Nostr connections

The default relays are now `wss://relay.snort.social` and `wss://relay.nostr.net`. Existing custom relay settings remain in place. Each armed action keeps its own relay list.
