# Security and privacy

Notification Access permits reading sensitive notification content. Approve it only on a trusted installation. Android can display forwarded text under your notification and lock screen preferences. Disable previews on sensitive devices. Revoke Notification Access and Usage Access in Android settings to stop these capabilities.

- The application requests no Internet, overlay, broad package enumeration or photo-library access. No analytics SDK is bundled. Android and the source applications can perform their own network operations.
- The listener requires Android’s notification listener binding permission. The expanded activity is private. The launcher is public. The app ignores notifications from other user handles, filters secret and media content, and only forwards activity intents created by the posting UID or an app launch intent.
- Recent speed samples and notification references stay in process memory. Preferences retain switches, estimated backlog state and a short status that may include timing or byte counts. System diagnostics can contain operational events.
- Optional resume uses app usage events and creates a zero-byte entry in Pictures/.IslandBridge to trigger media observers. Deletion is attempted after 500 ms. A crash or provider failure can leave an entry. Other media apps can observe that change. Resume is off by default for new installations. Existing configurations can retain it. Disable it on managed devices unless this behavior is approved.
- This is a compatibility layer. Automatic retries can use data or battery. Limit backup networks in Immich. Operating system restrictions and upstream changes can interrupt updates.

## Deployment

Use a protected release signing identity, review the exact source revision, test device policy and lock screen behavior, and stage updates with rollback planning. The local development certificate is unsuitable for organizational distribution. This project has no independent security certification.

Report concerns privately through [GitHub private reporting](https://github.com/va1orance/islandbridge/security/advisories/new). Do not attach unredacted notifications, keys, logs, photos or device identifiers to public issues.
