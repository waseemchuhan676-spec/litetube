// Top-level build file. Versions are pinned here so a future bump is a one-line change.
plugins {
    id("com.android.application") version "8.5.2" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    // Firebase Analytics (v1.13.1): google-services.json lives in app/.
    id("com.google.gms.google-services") version "4.4.2" apply false
}
