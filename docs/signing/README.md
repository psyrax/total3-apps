# Signing identity for apps on the Clip Total 3

A **clean** system image decides whether an app may use the card readers by package name **and**
signing certificate, and a privileged system app (Wired) only accepts updates signed like the
copy inside the image. So released apps are signed with one stable key, not with the
per-machine Android debug key, which changes whenever it is regenerated.

A **lab** image (since 2026-12-25) no longer checks the certificate for the readers: any
installed app reaches them, whatever key signed it (see `../DEVICE.md`). The stable key still
matters there for Wired, and for installing a new version over an old one, which Android only
allows when both carry the same certificate.

- Public certificate (hex-encoded DER): `total3apps-cert.hex`
- SHA-256: `ED:A6:F8:34:DD:38:4A:57:4E:7A:2B:48:6D:4D:01:26:7D:DE:E0:12:9E:C1:0D:C4:D7:00:49:1D:31:DE:98:E4`
- Subject `CN=total3-apps, O=iwakura.cc`, RSA 3072, valid until 2056-12-12. Created 2026-12-20.
- Keystore: `~/Library/Android/keys/total3-apps.jks` (PKCS12, alias `total3apps`, mode 600). It is
  not in git and must never be. Its password is in KeePass (`kpi`), entry
  "total3-apps firma Android (keystore)".

`tools/build.sh` signs with this key when the keystore exists; otherwise the build falls back to
the debug key: fine for the readers on a lab image, not admitted on a clean one.

If the keystore is lost, apps signed with a new key cannot update the installed ones, and on a
clean image stop being recognized until the image is rebuilt with the new certificate. Keep a copy of the `.jks` somewhere safe.
