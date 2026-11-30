package com.easytier.special

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** 开机/升级后自动拉起服务（需已授权 VPN 且开启 auto_connect） */
class BootReceiver : BroadcastReceiver() {
    companion object {
        private const val TAG = "BootReceiver"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val a = intent.action ?: return
        if (a == Intent.ACTION_BOOT_COMPLETED ||
            a == Intent.ACTION_MY_PACKAGE_REPLACED ||
            a == Intent.ACTION_PACKAGE_REPLACED ||
            a == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            a == "android.intent.action.QUICKBOOT_POWERON" ||
            a == "com.htc.intent.action.QUICKBOOT_POWERON"
        ) {
            CrashLog.install(context)
            val cfg = ConfigStore(context)
            if (!cfg.bootAutoStart) {
                CrashLog.i("收到 $a，但开机自启开关已关闭")
                return
            }
            CrashLog.i("收到 $a，尝试自动连接")
            try {
                EtService.autoStartIfNeeded(context)
            } catch (t: Throwable) {
                CrashLog.e("自启失败: ${t.message}")
            }
        }
    }
}

/**
 * 后台保活兜底：车机 ROM 常把后台服务清掉，用户解锁屏幕或系统广播到来时
 * 检查一次服务是否还活着，不活就拉起来。只做「检查+拉起」，不做任何连接决策。
 */
class KeepAliveReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        try {
            CrashLog.install(context)
            val cfg = ConfigStore(context)
            if (!cfg.bootAutoStart) return
            if (!cfg.isConfigured) return
            if (!EtService.isServiceRunningStatic()) {
                CrashLog.i("保活检查：服务已不在，重新拉起")
                EtService.start(context)
            }
        } catch (t: Throwable) {
            Log.w("KeepAlive", "保活检查失败: ${t.message}")
        }
    }
}
