package com.v2ray.ang.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.v2ray.ang.AppConfig
import com.v2ray.ang.handler.AngConfigManager
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface UrlSchemeUiState {
    data object Idle : UrlSchemeUiState
    data object Confirmation : UrlSchemeUiState
    data object Importing : UrlSchemeUiState
    data class Result(val success: Boolean) : UrlSchemeUiState
    data object Invalid : UrlSchemeUiState
}

class UrlSchemeViewModel internal constructor(
    private val ioDispatcher: CoroutineDispatcher,
    private val importScope: CoroutineScope?,
    private val importExecutor: suspend (String) -> Pair<Int, Int>,
    private val errorLogger: (String, Throwable) -> Unit
) : ViewModel() {

    @Suppress("unused")
    constructor() : this(
        ioDispatcher = Dispatchers.IO,
        importScope = null,
        importExecutor = { url -> AngConfigManager.importBatchConfig(url, "", false) },
        errorLogger = { message, throwable -> LogUtil.e(AppConfig.TAG, message, throwable) }
    )

    private val _state = MutableStateFlow<UrlSchemeUiState>(UrlSchemeUiState.Idle)
    val state: StateFlow<UrlSchemeUiState> = _state.asStateFlow()

    private var pendingUrl: String? = null

    private val workScope: CoroutineScope
        get() = importScope ?: viewModelScope

    fun submit(input: ExternalImportInput) {
        if (_state.value != UrlSchemeUiState.Idle) return
        when (val result = ExternalImportParser.parse(input)) {
            is ExternalImportResult.Valid -> {
                pendingUrl = result.url
                _state.value = UrlSchemeUiState.Confirmation
            }

            ExternalImportResult.Invalid -> {
                _state.value = UrlSchemeUiState.Invalid
            }
        }
    }

    fun confirm() {
        if (_state.value != UrlSchemeUiState.Confirmation) return
        val url = pendingUrl
        if (url.isNullOrEmpty()) {
            _state.value = UrlSchemeUiState.Invalid
            return
        }
        pendingUrl = null
        _state.value = UrlSchemeUiState.Importing
        workScope.launch(ioDispatcher) {
            val result = try {
                importExecutor(url)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errorLogger("External configuration import failed", e)
                0 to 0
            }
            _state.value = UrlSchemeUiState.Result(result.first + result.second > 0)
        }
    }

    fun cancel(): Boolean {
        if (_state.value != UrlSchemeUiState.Confirmation) return false
        pendingUrl = null
        _state.value = UrlSchemeUiState.Idle
        return true
    }
}
