package com.drdisagree.teledrive.core.crypto

/** What a key backup's plaintext header advertises, so the UI can prompt without the passphrase. */
data class KeyBackupInfo(val hint: String?)
