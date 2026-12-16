# Potato

A minimalist Pomodoro timer based on [Tomato v2.0.1](https://github.com/nsh07/Tomato), customized for personal Android use (`org.nsh07.pomodoro.personal`).

### What's different in this build?

- **Tomato v2.0.1 Core**: Includes Topics/presets, background force-close timer & alarm persistence, looping alarms, haptic feedback, and the fixed monotonic elapsed-time stat recording (`#278` / `#299`).
- **Firebase Live Cloud Sync**: Uses **Firebase Auth (Credential Manager Google Sign-In)** and **Cloud Firestore** (offline-capable) to sync Stats, Topics, and portable Settings across reinstalls and devices—without `WorkManager` `.db` dumps or app restarts.
- **All-Time Multi-Year Graphs**: Interactive **Lifetime** stats view with **Monthly**, **Yearly**, and **By Year** (daily chart + heatmap) views built to stay readable across 5+ years.
- **Calendar-Window Averages**: Daily averages divide across the full calendar window (`n` days) rather than active days only.
- **Clean Personal Build**: Potato branding & adaptive launcher icon, unlocked features out of the box, Play/RevenueCat & CI desktop packaging jobs stripped (`desktopApp/` and `jvmMain` with `NoOpCloudSyncManager` remain for KMP testing), and donation/promo links removed.
