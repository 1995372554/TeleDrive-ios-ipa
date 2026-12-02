package com.drdisagree.teledrive.core.files

/**
 * iOS deletes files without a system wide consent dialog, so the request carries no payload.
 */
actual class DeleteConsentRequest
