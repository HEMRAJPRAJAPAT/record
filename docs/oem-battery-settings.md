# OEM battery-optimization settings

The recorder app relies on a long-running foreground service
(`RemoteControlForegroundService`) to stay reachable for remote recording
commands. Standard Android battery optimization (Doze / App Standby) is
handled by asking the user to exempt the app via
`BatteryOptimizationHelper.requestIgnoreBatteryOptimizations`, which opens the
system's `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` dialog.

However, several large Android OEMs ship their own, additional battery/task
managers layered on top of stock Android. These can still kill or restrict a
foreground service even after the app has been granted the standard
"ignore battery optimizations" exemption, because they apply separate,
manufacturer-specific "autostart"/"background activity"/"app lock" rules.
This document lists the manual steps a user may need to take on each of
those OEMs' devices, in addition to completing the in-app onboarding flow.

> **Note:** These steps are written from publicly available documentation
> and community reports about each manufacturer's battery management UI
> (menu names, wording, and navigation paths), not from direct testing on
> physical hardware. Menu labels and locations vary across OEM skin
> versions (e.g. MIUI 12 vs 14, ColorOS 11 vs 14) and change between OS
> releases. **This guide should be verified against a physical device of
> each brand when one becomes available**, and updated with corrections
> and current screenshots at that time (see design doc §4, OEM
> limitation).

## Xiaomi / Redmi / POCO (MIUI / HyperOS)

MIUI's "Autostart" and battery saver restrictions are a common cause of
killed background services.

1. Open **Settings → Apps → Manage apps**, find **Recorder**, and tap it.
2. Under **Battery saver**, choose **No restrictions**.
3. Go back to **Settings → Apps → Permissions → Autostart** (sometimes
   found under **Settings → Apps → Manage apps → Permissions** or in the
   separate **Security** app under **Permissions → Autostart**), find
   **Recorder**, and enable autostart.
4. If using **MIUI Optimization**/**Memory & storage** aggressive cleanup,
   also open the **Security** app → **Boost speed** / **Memory cleanup**
   settings and add Recorder to the "do not clean up" or "locked apps"
   list (lock it from the recent-apps/multitasking view by long-pressing
   the app card and tapping the lock icon, if available).

## Oppo (ColorOS)

1. Open **Settings → Battery → App Battery Management** (or
   **Settings → Additional Settings → App management**, depending on
   version), find **Recorder**.
2. Set battery usage to **Allow background activity** /
   **Don't optimize**.
3. Open **Settings → Apps → App management → Recorder → Battery usage**
   and disable **"Sleep"**/**"Freeze after screen-off"** style
   restrictions if present.
4. Enable **Auto-launch** (sometimes called **Startup Manager**) for
   Recorder, usually under **Settings → Privacy permissions → Startup
   Manager** or **Settings → Battery → Startup Manager**.

## Vivo (Funtouch OS / OriginOS)

1. Open **Settings → Battery → Background power consumption management**
   (or **High background power consumption apps**), find **Recorder**,
   and allow it to run in the background.
2. Open **Settings → More settings → Applications → Autostart** (or
   **i Manager → App manager → Autostart manager**) and enable autostart
   for Recorder.
3. In the recent-apps/multitasking view, lock Recorder's app card (if the
   device supports locking cards) so the system task cleaner does not
   close it.

## Samsung (One UI)

Samsung's battery management is generally closer to stock Android but
still has an extra "sleeping apps" layer.

1. Open **Settings → Apps**, find **Recorder**, tap **Battery**, and set
   it to **Unrestricted** (not "Optimized" or "Restricted").
2. Open **Settings → Battery and device care → Battery → Background usage
   limits**, and make sure Recorder is **not** listed under **Sleeping
   apps**, **Deep sleeping apps**, or **Never sleeping apps'** opposite
   (i.e. remove it from any sleep/hibernation list it may have been
   auto-added to).
3. If **Adaptive battery** aggressively restricts rarely-used apps,
   confirm Recorder is excluded, since it may be opened infrequently
   between pairing sessions while still needing its background service
   to keep running.

## General guidance shown in-app

Because these OEM-specific screens cannot be opened programmatically with
a single, reliable intent across manufacturers and OS versions, the
in-app onboarding flow only triggers the standard Android
"ignore battery optimizations" dialog directly. If remote control still
stops working after that step on an affected device, direct the user to
this document (or an equivalent help screen) for the manufacturer-specific
steps above.
