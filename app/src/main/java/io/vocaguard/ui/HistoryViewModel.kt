package io.vocaguard.ui

import android.app.Application
import io.vocaguard.R
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.vocaguard.data.CallTranscript
import io.vocaguard.data.ScamDatabaseManager
import io.vocaguard.data.ScamType
import io.vocaguard.data.TranscriptRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val PAGE_SIZE = 30

/** Active search/filter criteria for the History tab. */
data class HistoryFilter(
    val searchQuery: String = "",
    val scamTypeFilter: String? = null, // null = all types
    val showScamOnly: Boolean = false
)

sealed class SnackbarEvent {
    data class Success(val message: String) : SnackbarEvent()
    data class Error(val message: String, val throwable: Throwable?) : SnackbarEvent()
}

class HistoryViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = TranscriptRepository.getInstance(application)
    private val scamDb = ScamDatabaseManager.getInstance(application)

    private val _filter = MutableStateFlow(HistoryFilter())
    val filter: StateFlow<HistoryFilter> = _filter.asStateFlow()

    private val _currentPage = MutableStateFlow(1)

    /** A message in the app's chosen language (looked up per call; see SettingsViewModel.str). */
    private fun str(@androidx.annotation.StringRes id: Int, vararg args: Any?): String =
        io.vocaguard.LocaleHelper.wrap(getApplication()).getString(id, *args)

    private val _snackbarEvent = MutableSharedFlow<SnackbarEvent>(extraBufferCapacity = 1)
    val snackbarEvent: SharedFlow<SnackbarEvent> = _snackbarEvent.asSharedFlow()

    /** All transcripts from DB (newest first, up to MAX_STORED). */
    private val allTranscripts: StateFlow<List<CallTranscript>> = repository.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Transcripts matching the current filter. */
    val filteredTranscripts: StateFlow<List<CallTranscript>> =
        combine(allTranscripts, _filter) { all, f ->
            all.filter { transcript ->
                val q = f.searchQuery.trim()
                val matchesQuery = q.isEmpty() ||
                    transcript.text.contains(q, ignoreCase = true) ||
                    transcript.phoneNumber.contains(q, ignoreCase = true)
                val matchesType = f.scamTypeFilter == null ||
                    transcript.detectedScamTypes.any { it == f.scamTypeFilter }
                val matchesScamOnly = !f.showScamOnly || (transcript.detectedScamTypes.isNotEmpty() && !transcript.isFalsePositive)
                matchesQuery && matchesType && matchesScamOnly
            }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Current page of filtered transcripts shown in the list (page × PAGE_SIZE items). */
    val displayedTranscripts: StateFlow<List<CallTranscript>> =
        combine(filteredTranscripts, _currentPage) { filtered, page ->
            filtered.take(page * PAGE_SIZE)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** True when there are more filtered items beyond the currently displayed page. */
    val hasMore: StateFlow<Boolean> =
        combine(filteredTranscripts, _currentPage) { filtered, page ->
            filtered.size > page * PAGE_SIZE
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    // ── Filter controls ──────────────────────────────────────────────────────

    fun setSearchQuery(query: String) {
        _filter.value = _filter.value.copy(searchQuery = query)
        _currentPage.value = 1
    }

    fun setScamTypeFilter(type: String?) {
        _filter.value = _filter.value.copy(scamTypeFilter = type)
        _currentPage.value = 1
    }

    fun setShowScamOnly(show: Boolean) {
        _filter.value = _filter.value.copy(showScamOnly = show)
        _currentPage.value = 1
    }

    fun clearFilters() {
        _filter.value = HistoryFilter()
        _currentPage.value = 1
    }

    fun loadMore() {
        _currentPage.value++
    }

    // ── Mutations ─────────────────────────────────────────────────────────────

    fun delete(id: Long) {
        viewModelScope.launch {
            try {
                repository.delete(id)
                _snackbarEvent.emit(SnackbarEvent.Success(str(R.string.hist_vm_deleted)))
            } catch (e: Exception) {
                CrashReporter.recordException(e)
                _snackbarEvent.emit(SnackbarEvent.Error(str(R.string.hist_vm_delete_failed, e.message), e))
            }
        }
    }

    fun reportScamNumber(phoneNumber: String, scamType: ScamType, transcriptId: Long = 0L) {
        viewModelScope.launch {
            try {
                scamDb.reportScamNumber(phoneNumber, scamType)
                // Remove from whitelist if previously marked safe
                scamDb.removeFromWhitelist(phoneNumber)
                // Flag the transcript as scam so card turns red and "Scams only" filter includes it
                if (transcriptId != 0L) {
                    repository.markAsScam(transcriptId, scamType.name)
                }
                _snackbarEvent.emit(SnackbarEvent.Success(
                    str(io.vocaguard.R.string.hist_vm_reported_as, str(scamType.labelRes()))
                ))
                // Upload to community blocklist on the server
                uploadScamReport(phoneNumber, scamType)
            } catch (e: Exception) {
                CrashReporter.recordException(e)
                _snackbarEvent.emit(SnackbarEvent.Error(str(R.string.hist_vm_report_failed, e.message), e))
            }
        }
    }

    private fun uploadScamReport(phoneNumber: String, scamType: ScamType) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val body = org.json.JSONObject().apply {
                    put("number", phoneNumber)
                    put("type", scamType.name)
                    put("reporter", io.vocaguard.service.ServerDetectionManager.getPhoneNumber())
                }.toString()
                val request = io.vocaguard.service.ServerApi.request("/report-scam")
                    .post(body.toRequestBody("application/json".toMediaType()))
                    .build()
                io.vocaguard.service.ServerApi.client.newCall(request).execute().use { response ->
                    android.util.Log.i("HistoryViewModel", "Scam report uploaded: ${response.code}")
                }
            } catch (e: Exception) {
                android.util.Log.w("HistoryViewModel", "Failed to upload scam report: ${e.message}")
            }
        }
    }

    private fun uploadScamRemoval(phoneNumber: String) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val body = org.json.JSONObject().apply {
                    put("number", phoneNumber)
                    put("reporter", io.vocaguard.service.ServerDetectionManager.getPhoneNumber())
                }.toString()
                val request = io.vocaguard.service.ServerApi.request("/remove-scam")
                    .post(body.toRequestBody("application/json".toMediaType()))
                    .build()
                io.vocaguard.service.ServerApi.client.newCall(request).execute().use { response ->
                    android.util.Log.i("HistoryViewModel", "Scam removal uploaded: ${response.code}")
                }
            } catch (e: Exception) {
                android.util.Log.w("HistoryViewModel", "Failed to upload scam removal: ${e.message}")
            }
        }
    }

    fun addToWhitelist(phoneNumber: String, transcriptId: Long = 0L) {
        viewModelScope.launch {
            try {
                scamDb.addToWhitelist(phoneNumber)
                if (transcriptId != 0L) {
                    repository.markAsFalsePositive(transcriptId)
                }
                _snackbarEvent.emit(SnackbarEvent.Success(str(R.string.hist_vm_safe_added, phoneNumber)))
                // Remove from community blocklist on the server
                uploadScamRemoval(phoneNumber)
            } catch (e: Exception) {
                CrashReporter.recordException(e)
                _snackbarEvent.emit(SnackbarEvent.Error(str(R.string.hist_vm_safe_failed, e.message), e))
            }
        }
    }

    @Suppress("unused") // kept for potential future use from other UI surfaces
    fun markAsFalsePositive(id: Long) {
        viewModelScope.launch {
            try {
                repository.markAsFalsePositive(id)
                _snackbarEvent.emit(SnackbarEvent.Success(str(R.string.hist_marked_safe)))
            } catch (e: Exception) {
                CrashReporter.recordException(e)
                _snackbarEvent.emit(SnackbarEvent.Error(str(R.string.hist_vm_update_failed, e.message), e))
            }
        }
    }

    // ── Export ────────────────────────────────────────────────────────────────

    /**
     * Formats currently-filtered transcripts as plain text for sharing.
     */
    fun exportAsText(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        fun typeNames(types: List<String>) = types.joinToString { n ->
            ScamType.entries.firstOrNull { it.name == n }?.let { str(it.labelRes()) } ?: n }
        val sb = StringBuilder(str(io.vocaguard.R.string.exp_title)).append("\n")
        sb.append(str(io.vocaguard.R.string.exp_generated, fmt.format(Date()))).append("\n")
        sb.append("=".repeat(50)).append("\n\n")
        filteredTranscripts.value.forEach { t ->
            sb.append(str(io.vocaguard.R.string.exp_date, fmt.format(Date(t.timestamp)))).append("\n")
            if (t.phoneNumber.isNotEmpty()) sb.append(str(io.vocaguard.R.string.exp_number, t.phoneNumber)).append("\n")
            if (t.detectedScamTypes.isNotEmpty()) {
                sb.append(str(io.vocaguard.R.string.exp_types, typeNames(t.detectedScamTypes))).append("\n")
            }
            sb.append(str(io.vocaguard.R.string.exp_transcript)).append("\n${t.text}\n")
            sb.append("-".repeat(40)).append("\n\n")
        }
        return sb.toString()
    }

    /**
     * Formats currently-filtered transcripts as CSV (RFC 4180 quoted fields).
     */
    fun exportAsCsv(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        val header = listOf(io.vocaguard.R.string.exp_csv_date, io.vocaguard.R.string.hist_phone_number,
            io.vocaguard.R.string.exp_csv_types, io.vocaguard.R.string.exp_csv_transcript)
            .joinToString(",") { "\"" + str(it).replace("\"", "\"\"") + "\"" }
        val sb = StringBuilder(header).append("\n")
        filteredTranscripts.value.forEach { t ->
            val date  = fmt.format(Date(t.timestamp))
            val phone = t.phoneNumber
            val types = t.detectedScamTypes.joinToString(";") { n ->
                ScamType.entries.firstOrNull { it.name == n }?.let { str(it.labelRes()) } ?: n }.replace("\"", "\"\"")
            val text  = t.text.replace("\"", "\"\"")
            sb.append("\"$date\",\"$phone\",\"$types\",\"$text\"\n")
        }
        return sb.toString()
    }
}
