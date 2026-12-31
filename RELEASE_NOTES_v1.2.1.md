# omsCompanion v1.2.1

This desktop maintenance release updates Jackson Databind, Core and Annotations from 2.18.9 to 2.18.13. It addresses five Dependabot alerts for the JSON library bundled with v1.2.

## Upgrade from v1.2

1. Quit omsCompanion from the tray.
2. Replace `omscompanion.jar` in your existing installation and restart the companion. The Windows launcher `oms.cmd` is unchanged.
3. Keep your existing keys, settings and remote action enrollments. No file conversion, new pairing or OneMoreSecret update is required for this patch.

## Dependency verification

Three additional alerts referred to Bouncy Castle 1.84. The project [removed that dependency](https://github.com/stud0709/oms_companion/commit/e206a9910a70756d8708759e5fa36d84e4fcaf01) before v1.2. We verified that the v1.2 and v1.2.1 JARs contain no Bouncy Castle classes.
