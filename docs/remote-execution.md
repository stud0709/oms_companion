# Remote execution

Remote actions release an encrypted script to a running omsCompanion. They do not power on or wake a sleeping computer.

## Enrollment and bindings

1. In omsCompanion, open **Remote execution** from the tray menu. Select a `.cmd`, `.ps1`, or `.sh` script, its interpreter, interpreter arguments (one per line), working directory, timeout, and an OMS public key. Review **Nostr relays**, initially filled from `nostr_relays` in the companion configuration. Enter one `wss://` relay URL per line, or use **Reset defaults** to restore the built-in list. The relay list is required and saved separately for each armed action; changing it does not change pairing preferences or existing actions.
2. Optionally select **Encrypt execution records** and choose a public key for the records. This key can differ from the OMS key used for the script and enrollment. Choose **Arm encrypted snapshot**. The original source is retained. Encrypted snapshots, enrollment envelopes, local receiver credentials, and execution records live in the working directory's private `remote-actions` folder. Do not share that folder.
3. Scan the enrollment QR in OneMoreSecret and authenticate to decrypt it. Give the binding a name and choose its trigger and protection.
4. To trigger additional computers with the same PIN, scan each computer's enrollment QR and choose **Add action here** on the existing binding.

When at least one remote binding is enabled, long-press the lock button on the OneMoreSecret scanner to open the existing PIN keypad at any time, including when the workspace is already unlocked or app PIN protection is disabled. A normal tap keeps its existing lock behavior. A valid action PIN closes the keypad before any required fingerprint authentication and delivery; it does not unlock protected operations or change the unlock interval. Action PINs work without app PIN protection. Normal unlock and panic PINs require app PIN protection to be configured and enabled. Entering a normal PIN from the shortcut also starts the configured unlock interval; entering a panic PIN runs the same central panic procedure, including key deletion and silent delivery. Incorrect PINs use the configured remaining-attempt limit, while valid action PINs do not count as incorrect attempts. Disabling or deleting all bindings disables the long-press shortcut.

PIN-only credentials are encrypted at rest with an Android Keystore key that requires no biometric authentication. PIN + fingerprint credentials require one strong biometric authentication for the entire binding. Android's system prompt may offer another enrolled strong biometric modality on devices that support it. Panic bindings cannot require biometric authentication.

The configuration has no version field. It is stored in the existing encrypted OMS preferences. Each binding has a separately encrypted credential bundle; there is no unprotected library of trigger credentials. Fingerprint-protected bundles cannot be opened merely by changing a configuration flag. Trigger storage is excluded from cloud backup and device transfer; enroll again on a new device.

On companion startup, a missing or blank `nostr_relays` entry is written immediately to `omscompanion.properties` with the default relay URLs and an explanatory comment. Override it with comma-separated `wss://` URLs and restart. Existing custom values are preserved. Existing armed actions retain their enrolled relay list; rearm and reenroll those actions to change their relays.

Manage bindings under **Settings → Remote execution**. Editing a fingerprint-protected binding first requires authentication. Reimport an enrollment QR to bind an action to another PIN. Disabling a phone binding prevents its local use; disable or delete the action on the companion to revoke all phone copies of that enrollment. Accepted executions may already be running.

In the companion, select an armed action and expand **Selected action's Nostr connection** to view its actual saved topic and relay list. Editing the arming form affects new actions; rearm and reenroll to move an existing action to different relays.

## Delivery and execution

Every PIN entry creates a new execution ID for each destination. The sender publishes an encrypted, signed authorization on that action's topic. Companion responses are authenticated and encrypted with a reply key specific to that execution. Recent delivery states are available in the Android remote-execution settings during the current process lifetime.

Authorization expires after 45 seconds. The sender retries the same authorization while awaiting acceptance. Each destination operates independently: one unavailable computer does not block another. A companion checks the enrolled sender, destination, script/configuration digest, expiry, and execution ID. It authenticates the entire script before launching a locally configured interpreter. Network messages cannot choose a command or path.

The companion durably claims execution before launch. Duplicate relay delivery and restart do not cause a second execution. A crash after claiming but before recording a result leaves an **uncertain** result, which is not automatically rerun. Each action runs at most one process at a time; different actions can run concurrently, up to four per companion. Exit code, timeout, failure, captured stdout/stderr, and attachment manifests are recorded locally. The default timeout is 60 seconds, configurable from 1 to 3600 seconds. Snapshots are limited to 1 MiB.

Armed actions are repeatable: another PIN entry creates another authorization. Once the companion has received a script key, encryption cannot force it to forget that key; subsequent execution control depends on the authenticated authorization checks and a trusted companion installation.

## Execution record protection

Record encryption is saved in each job definition. For an existing action, select it and choose **Record protection** to enable encryption, change the public key, or return to plaintext records. The change applies to future executions; an execution already accepted keeps its original setting. Existing records are not converted, and phone reenrollment is not needed. Older job definitions continue to write plaintext records until encryption is enabled.

Records contain the action ID, execution ID, and outcome. They do not contain script stdout or stderr. Protected records are ordinary OMS v1 encrypted files under `remote-actions/ledger/<execution-id>.oms`; unprotected records keep the `.json` extension. The initial execution claim and final result are both encrypted when protection is enabled. No plaintext result sidecar is saved. Filenames and filesystem times remain visible.

Open **Execution results**, select a protected record, and choose **Decrypt and show**. Approve the key request in OneMoreSecret over the current Nostr pairing, or scan the displayed QR and enter the response when no pairing is active. The companion authenticates the complete record before displaying it, keeps the decrypted content in memory, and clears the display when the selection changes or the viewer closes. Cancelling or supplying an invalid response does not reveal the record. Unprotected and older records remain directly viewable. The viewer lists the latest 20 records; this does not delete older files.

Encrypted records still prevent replay without requiring decryption. The companion caches recent completed statuses only in memory. After restart, or once a status leaves that cache, a duplicate authorization for a protected record returns **uncertain** and never runs the job again; decrypt the saved record to inspect its outcome. If record encryption or persistence fails before the durable claim is written, the job is not launched. If saving the final result fails, the encrypted claim remains and the reported result is **uncertain**.

## Script output and attachments

The companion captures UTF-8 stdout and stderr separately. Each stream defaults to 2048 bytes; set **Output bytes per stream** when arming, or select an existing job and choose **Output & attachments** (1–8192 bytes). Output continues to be drained after the limit, so a verbose script cannot block on a full pipe. Responses mark truncated streams; the total encrypted-result message budget can truncate text further. Older jobs use the default output limit.

Declare each attachment on its own complete stdout line:

```text
Captured camera image.
$${"attachment":"C:\\image202612131823001.jpg","name":"Front door.jpg","mimetype":"image/jpeg","delete":true}$$
Finished.
```

Emit multiple declaration lines for multiple attachments. `attachment` is required; relative paths resolve against the job's working directory. `name` is optional and defaults to the basename, `mimetype` defaults to `application/octet-stream`, and `delete` defaults to false. Use JSON escaping for Windows backslashes. Stdout declaration lines are removed from text output; malformed or excess declarations produce a generic attachment error without returning the local path. Stderr is diagnostic text and never interpreted as an attachment command.

Limits: four attachments per execution, 10 MiB each, 16 KiB per declaration line, and a bounded manifest within the relay response limit. Use a simple filename for `name`, without directories or reserved filename characters. Duplicate source paths, symbolic-link files, and files inside the companion's private remote-action or public-key directories are refused.

New jobs preset **https://nostr.download** as an editable public Blossom server; it was checked with a synthetic encrypted binary upload/download on 7 December 2026. Other servers can be selected; they must support binary `PUT /upload` and public HTTPS downloads of the unchanged ciphertext. A blank server disables uploads and retains the original attachment. Older jobs without an upload setting stay disabled until configured. No file is uploaded merely by configuring a job: uploads occur only after a script emits a valid attachment declaration. The server sees encrypted bytes and upload authorization metadata, not the filename, original MIME type, local path, or decryption key. Availability and storage retention follow the selected server's policy; the companion does not guarantee permanent storage or automatically delete remote blobs.

The companion encrypts each file with a fresh AES-256-GCM key and nonce. It checks the upload descriptor and downloads the blob to verify its hash before accepting the upload. The encrypted execution response contains the filename, MIME type, size, URL, ciphertext hash, key, and nonce. Source files marked `"delete":true` are deleted only after a verified upload **and** durable execution-record persistence. Missing servers, failed uploads, invalid declarations, changed source files, or failed record writes retain the original. Script status and attachment-transfer errors are separate.

Under **Settings → Remote execution → Recent deliveries** on the phone, expand **Output and attachments**. Stdout, stderr, truncation notices, and attachment errors are displayed separately. Tap **Load image** or **Download** to fetch an attachment; the phone verifies the declared size, SHA-256, and full AES-GCM authentication before displaying plaintext. Images have a bounded-resolution preview. **Save** chooses a document destination with the supplied name; **Open** and **Share** explicitly grant another application access to a temporary decrypted copy. Downloads are never automatic. Results and keys remain in memory for the current process, and panic clears them and suppresses its own results.

The same output and manifests are saved in the companion's execution records. Enable **Record protection** if you want captured output and attachment keys encrypted at rest; unprotected records contain them in plaintext. Upload and output settings apply to future executions without phone reenrollment. Requests still receive an immediate acceptance response; the phone's background result listener allows up to 70 minutes 15 seconds from dispatch to include script execution and bounded attachment transfers. As before, app termination or loss of connectivity can prevent receipt; it never causes automatic re-execution.

## Panic behavior and limits

The central panic procedure prepares all messages before deleting local keys and bindings. Prepared messages contain no reusable sender or transport credentials. Local deletion does not wait for the network, and delivery preparation failure does not prevent local panic. Panic delivery uses independent sockets and is silent.

Pending delivery exists only in memory; process termination, Android background restrictions, network loss, or an offline companion can prevent delivery. There is no persistent retry outbox, foreground service, distributed transaction, or delivery guarantee. The Nostr topic is routing metadata, not a secret or an authorization mechanism. The current temporary Nostr pairing is independent of remote-action enrollment.

Scripts run with the companion user's privileges. There is no privilege elevation, remote script upload, or interactive shell. Editing a source script or execution settings requires arming a new action and enrolling it. Use harmless scripts to test enrollment and delivery before assigning real panic actions.
