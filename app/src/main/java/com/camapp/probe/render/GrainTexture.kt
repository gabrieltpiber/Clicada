package com.camapp.probe.render

/** How the grain of a film is made. The engine knows them by their place in here, counted from 1. */
internal enum class GrainTexture {
    /** Hard-edged crystals, each of which is there or not. */
    Crystals,

    /** Soft clouds of dye that overlap, small and large, as a scanner sees them. */
    Clouds,
}

/** What grain develops on. None of them changes a pixel. The engine knows them by their place in here. */
internal enum class GrainBackend { Processor, Vulkan, Gles }
