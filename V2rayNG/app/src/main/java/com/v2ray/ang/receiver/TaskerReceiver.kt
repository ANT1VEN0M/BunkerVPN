package com.v2ray.ang.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.text.TextUtils
import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.LauncherManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.TaskerAuth
import com.v2ray.ang.util.LogUtil

class TaskerReceiver : BroadcastReceiver() {

    /**
     * This method is called when the BroadcastReceiver is receiving an Intent broadcast.
     * It retrieves the bundle from the intent and checks the switch and guid values.
     * Depending on the switch value, it starts or stops the V2Ray service.
     *
     * @param context The Context in which the receiver is running.
     * @param intent The Intent being received.
     */
    override fun onReceive(context: Context, intent: Intent?) {
        try {
            val bundle = intent?.getBundleExtra(AppConfig.TASKER_EXTRA_BUNDLE) ?: return
            val switch = bundle.getBoolean(AppConfig.TASKER_EXTRA_BUNDLE_SWITCH, false)
            val guid = bundle.getString(AppConfig.TASKER_EXTRA_BUNDLE_GUID).orEmpty()

            if (TextUtils.isEmpty(guid)) {
                return
            }

            val providedToken = bundle.getString(AppConfig.TASKER_EXTRA_BUNDLE_TOKEN)
            val senderPackage = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                getSentFromPackage()
            } else {
                null
            }
            if (!TaskerAuth.isAuthorized(
                    providedToken = providedToken,
                    expectedToken = MmkvManager.getTaskerToken(),
                    senderPackage = senderPackage,
                    sdkInt = Build.VERSION.SDK_INT
                )
            ) {
                LogUtil.w(AppConfig.TAG, "Rejected unauthorized Tasker broadcast")
                return
            }

            if (switch) {
                if (guid == AppConfig.TASKER_DEFAULT_GUID) {
                    LauncherManager.startServiceFromToggle(context)
                } else {
                    LauncherManager.startService(context, guid)
                }
            } else {
                LauncherManager.stopService(context)
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Error processing Tasker broadcast", e)
        }
    }
}
