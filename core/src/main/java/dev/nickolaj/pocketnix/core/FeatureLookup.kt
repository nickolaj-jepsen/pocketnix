package dev.nickolaj.pocketnix.core

import android.content.Context

/** The registered feature of [T], for a build whose feature list always has it; throws when it doesn't. */
inline fun <reified T : Feature> FeatureHost.requireFeature(): T = feature<T>() ?: error("this build has no ${T::class.simpleName}")

/** The application, as the [FeatureHost] every activity, service and provider reaches the app through. */
val Context.featureHost: FeatureHost get() = applicationContext as FeatureHost

/** [FeatureHost.requireFeature] on this context's application. */
inline fun <reified T : Feature> Context.requireFeature(): T = featureHost.requireFeature()
