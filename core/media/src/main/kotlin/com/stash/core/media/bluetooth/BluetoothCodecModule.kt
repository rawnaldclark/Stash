package com.stash.core.media.bluetooth

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

/** The Bluetooth codec restore's Android implementations of its two seams (both faked in the controller's tests). */
@Module
@InstallIn(SingletonComponent::class)
abstract class BluetoothCodecModule {

    @Binds
    @Singleton
    abstract fun bindAccess(impl: ReflectionBluetoothCodecAccess): BluetoothCodecAccess

    @Binds
    @Singleton
    abstract fun bindAssociation(impl: AndroidCompanionDeviceAssociation): CompanionDeviceAssociation
}
