package com.flycast.emulator;

import androidx.core.content.FileProvider;

/**
 * Custom FileProvider subclass so this library's authority
 * (${applicationId}.flycast.provider) does not conflict with
 * other modules that register their own FileProvider.
 */
public class FlycastFileProvider extends FileProvider {
}
