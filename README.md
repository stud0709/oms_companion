# ![App Icon](readme_images/qr-code.png) omsCompanion

The supplementary desktop software for [OneMoreSecret](https://github.com/stud0709/OneMoreSecret). Its main purpose is to bridge the *Air Gap* between your desktop PC and the OneMoreSecret app on your phone, enabling secure cryptographic operations for passwords, TOTP tokens, and files.

---

## 📖 Documentation

All guides, setup instructions, and feature references are available in the **[omsCompanion Wiki](https://github.com/stud0709/oms_companion/wiki)**:

- 🚀 **[Setting Up](https://github.com/stud0709/oms_companion/wiki/Setting-Up)** – Requirements, installation, and launch options.
- 🔑 **[Key Management](https://github.com/stud0709/oms_companion/wiki/Key-Management)** – Creating private keys, importing public keys, and backups.
- 📋 **[Passwords & TOTP Tokens](https://github.com/stud0709/oms_companion/wiki/Passwords-and-TOTP)** – Clipboard encryption/decryption, animated GIFs, and password generator.
- 📁 **[File Encryption & Decryption](https://github.com/stud0709/oms_companion/wiki/File-Encryption-and-Decryption)** – Hybrid RSA/AES-256 file cryptography and air-gap decryption.
- 🔄 **[FileSync](https://github.com/stud0709/oms_companion/wiki/FileSync)** – Maintain an encrypted mirror of folders in the cloud.
- ⚡ **[Nostr Connection](https://github.com/stud0709/oms_companion/wiki/Nostr-Connection)** – Fast, zero-configuration device pairing over decentralized Nostr relays.
- **[Remote execution](docs/remote-execution.md)** – Arm encrypted scripts and trigger them from OneMoreSecret PIN bindings or its panic procedure. Optionally encrypt each job's execution records with a selected public key and approve decryption in OMS to view them. Capture script output and return encrypted file attachments, including camera images.

---

## Quick Start

Requires **Java Runtime Environment (JRE) 17+**.

```cmd
# Run directly with Java:
java -jar omscompanion.jar

# Or run silently in the background on Windows:
start javaw -jar omscompanion.jar
```

*omsCompanion* will minimize to your system tray. Double-click the tray icon to process clipboard data, or right-click to access the full menu.

### Command-line file encryption

Encrypt a file using an imported public-key alias, without starting the desktop application:

```cmd
java -jar omscompanion.jar encrypt --key "My key" "C:\Documents\report.pdf"
java -jar omscompanion.jar encrypt --key "My key" --output "C:\Backups\report.oms" "C:\Documents\report.pdf"
```

The first command writes `C:\Documents\report.pdf.oms`. Keys are read from `./public` in the current working directory; specify `--key-dir "C:\path\to\omscompanion\public"` when running elsewhere. The alias accepts either `My key` or its filename `My key.x.509`. The source is retained, and an existing destination is preserved unless `--force` is supplied. The input file and public-key file cannot be overwritten, even with `--force`.

CLI mode streams the file into an encrypted staging file and publishes the output only after encryption succeeds. It uses the current OMS v1 encrypted-file format and does not start the GUI, access the clipboard, connect to Nostr, load remote actions, purge desktop temporary files, or write desktop preferences. It can run alongside the tray application. Success prints the output path; errors go to stderr. Exit codes are **0** for success/help, **1** for encryption or file errors, and **2** for invalid arguments.

Use `java -jar omscompanion.jar --help` for all options. The Windows launcher also forwards arguments: `oms.cmd encrypt --key "My key" "C:\Documents\report.pdf"`. Running without arguments continues to start the desktop application.

---

## Issues & Support

For bug reports and feature requests, please open an issue on the [GitHub Issues tracker](https://github.com/stud0709/oms_companion/issues).

## Credits & License

- Icons by [Steve Schoger](https://www.iconfinder.com/search?q=&iconset=heroicons-solid)
- Application tray icon from [Flaticon](https://www.flaticon.com/free-icon/qr-code_630939?related_id=631000)
- Licensed under the [Apache License 2.0](LICENSE).

## OMS v1 compatibility

Update OneMoreSecret, omsCompanion and oms4web together. New messages are bare Base64 containing a binary `%OMS-` marker and protocol version 1; new encrypted files use `.oms`. Existing `oms00_` messages, `.oms00` files and RSA keys remain usable. Recreate Nostr pairings after updating. Existing clients cannot read v1 output.

See the [wire specification](docs/protocol-v1.md), [legacy format](docs/protocol-v0.md), and [transition/release checklist](docs/protocol-transition.md).
