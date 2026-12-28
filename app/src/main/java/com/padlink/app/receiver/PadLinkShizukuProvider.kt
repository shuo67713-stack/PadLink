package com.padlink.app.receiver

import android.os.Bundle
import rikka.shizuku.ShizukuProvider

/**
 * Serializes concurrent Shizuku binder delivery calls from the Shizuku server,
 * preventing an upstream Shizuku 13.x race in onBinderReceived / unlinkToDeath.
 */
class PadLinkShizukuProvider : ShizukuProvider() {
    @Synchronized
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        return super.call(method, arg, extras)
    }
}
