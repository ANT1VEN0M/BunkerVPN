package com.v2ray.ang.ui

import android.content.Intent
import android.os.Bundle
import androidx.activity.viewModels
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.v2ray.ang.R
import com.v2ray.ang.extension.toast
import com.v2ray.ang.extension.toastError
import com.v2ray.ang.ui.base.BaseComponentActivity
import com.v2ray.ang.ui.compose.ConfirmDialog
import com.v2ray.ang.ui.main.MainActivity

class UrlSchemeActivity : BaseComponentActivity() {

    private val viewModel: UrlSchemeViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val currentIntent = intent
        viewModel.submit(
            ExternalImportInput(
                action = currentIntent?.action,
                type = currentIntent?.type,
                text = currentIntent?.getStringExtra(Intent.EXTRA_TEXT),
                data = currentIntent?.dataString
            )
        )
    }

    @Composable
    override fun ScreenContent() {
        val state by viewModel.state.collectAsStateWithLifecycle()
        when (val current = state) {
            UrlSchemeUiState.Idle -> Unit

            UrlSchemeUiState.Confirmation -> {
                ConfirmDialog(
                    title = stringResource(R.string.external_import_title),
                    message = stringResource(R.string.external_import_message),
                    onConfirm = { viewModel.confirm() },
                    onDismiss = { if (viewModel.cancel()) finish() }
                )
            }

            UrlSchemeUiState.Importing -> {
                AlertDialog(
                    onDismissRequest = {},
                    title = { Text(stringResource(R.string.external_import_title)) },
                    text = { Text(stringResource(R.string.external_import_importing)) },
                    confirmButton = {}
                )
            }

            is UrlSchemeUiState.Result -> {
                LaunchedEffect(current) {
                    if (current.success) {
                        toast(R.string.import_subscription_success)
                    } else {
                        toast(R.string.import_subscription_failure)
                    }
                    openMain()
                }
            }

            UrlSchemeUiState.Invalid -> {
                LaunchedEffect(current) {
                    toastError(R.string.external_import_invalid)
                    openMain()
                }
            }
        }
    }

    private fun openMain() {
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }
}
