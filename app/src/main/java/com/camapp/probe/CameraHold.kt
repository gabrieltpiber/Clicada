package com.camapp.probe

import com.camapp.probe.resources.Heat
import com.camapp.probe.resources.ResourceState

/** Whether critical heat keeps the camera closed. Once it has, only the user opens it again. */
internal enum class CameraHold {
    Open,
    Cooling,
    ReadyToReopen;

    /** Where [phone] takes this. A photo that is being taken is finished first. */
    fun next(phone: ResourceState, shooting: Boolean): CameraHold = when {
        phone.heat >= Heat.CameraHeld -> if (this == Open && shooting) Open else Cooling
        this == Cooling && phone.canUseCamera -> ReadyToReopen
        else -> this
    }

    /** For when the user asks for the camera. Does nothing while the phone still has to cool. */
    fun reopen(): CameraHold = if (this == ReadyToReopen) Open else this
}
