package com.streamer.android.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.streamer.android.data.model.PersonProfile
import com.streamer.android.data.repository.StreamerRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

sealed interface PersonProfileUiState {
    data object Loading : PersonProfileUiState
    data class Success(val profile: PersonProfile) : PersonProfileUiState
    data class Error(val message: String) : PersonProfileUiState
}

class PersonDetailViewModel(
    private val repository: StreamerRepository,
    private val personName: String,
    private val roleHint: String,
    private val initialPhotoUrl: String
) : ViewModel() {

    private val _uiState = MutableStateFlow<PersonProfileUiState>(PersonProfileUiState.Loading)
    val uiState: StateFlow<PersonProfileUiState> = _uiState.asStateFlow()

    private val _showArabicBio = MutableStateFlow(true)
    val showArabicBio: StateFlow<Boolean> = _showArabicBio.asStateFlow()

    val isFollowed: StateFlow<Boolean> = repository.observeIsPersonFollowed(personName)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    init {
        loadProfile()
    }

    fun loadProfile() {
        viewModelScope.launch {
            _uiState.value = PersonProfileUiState.Loading
            runCatching {
                repository.fetchPersonProfile(
                    name = personName,
                    roleHint = roleHint,
                    initialPhotoUrl = initialPhotoUrl
                )
            }.fold(
                onSuccess = { profile ->
                    _uiState.value = PersonProfileUiState.Success(profile)
                },
                onFailure = {
                    _uiState.value = PersonProfileUiState.Success(
                        PersonProfile(
                            name = personName,
                            role = roleHint,
                            photoUrl = initialPhotoUrl.ifBlank { null }
                        )
                    )
                }
            )
        }
    }

    fun toggleFollow() {
        val current = (_uiState.value as? PersonProfileUiState.Success)?.profile
        viewModelScope.launch {
            repository.toggleFollowPerson(
                name = current?.name ?: personName,
                role = current?.role ?: roleHint,
                photoUrl = current?.photoUrl ?: initialPhotoUrl.ifBlank { null },
                knownFor = current?.knownFor
            )
        }
    }

    fun toggleBioLanguage() {
        _showArabicBio.value = !_showArabicBio.value
    }

    class Factory(
        private val repository: StreamerRepository,
        private val personName: String,
        private val roleHint: String,
        private val initialPhotoUrl: String
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return PersonDetailViewModel(repository, personName, roleHint, initialPhotoUrl) as T
        }
    }
}
