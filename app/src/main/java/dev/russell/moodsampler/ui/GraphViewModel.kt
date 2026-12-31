package dev.russell.moodsampler.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import dev.russell.moodsampler.AppGraph
import dev.russell.moodsampler.MoodSamplerApp

/** Factory helper wiring ViewModels to the manual DI graph. */
inline fun <reified VM : ViewModel> graphViewModelFactory(
    crossinline create: (AppGraph) -> VM,
): ViewModelProvider.Factory = viewModelFactory {
    initializer {
        val app = checkNotNull(this[APPLICATION_KEY]) as MoodSamplerApp
        create(app.graph)
    }
}

/** As [graphViewModelFactory], for a ViewModel with state that must survive process death. */
inline fun <reified VM : ViewModel> savedStateGraphViewModelFactory(
    crossinline create: (AppGraph, SavedStateHandle) -> VM,
): ViewModelProvider.Factory = viewModelFactory {
    initializer {
        val app = checkNotNull(this[APPLICATION_KEY]) as MoodSamplerApp
        create(app.graph, createSavedStateHandle())
    }
}
