package com.seasonyuu.fnmusic.core.automix

import com.seasonyuu.fnmusic.core.model.AutoMixComponent

/** Immutable PR #429 v2 releases. Runtime binaries are built into the APK, never downloaded. */
internal data class ModelAsset(
    val id: AutoMixComponent,
    val archive: String,
    val bytes: Long,
    val sha256: String,
    val prefix: String,
    val manifestSha256: String,
) {
    val allowedFiles get() = setOf("$prefix.onnx", "$prefix.check.json", "manifest.json", "LICENSE.txt")
    val urls get() = listOf(
        "https://github.com/SPlayer-Dev/SPlayer-Next/releases/download/AutoMix/$archive",
        "https://ghfast.top/https://github.com/SPlayer-Dev/SPlayer-Next/releases/download/AutoMix/$archive",
    )
    companion object {
        val all = listOf(
            ModelAsset(AutoMixComponent.Beat, "automix-beat-v2.zip", 76981537,
                "2bc9a93d9b69fe175294438f1f85ce1ca5d2e8f7bc5e1f0306cd3822eb5ec221", "beat-this",
                "1c1e699ce6b2666a5e921fbfcd645e927c6b817ebd0ab740c2ae91dd903288d7"),
            ModelAsset(AutoMixComponent.Demucs, "automix-demucs-v2.zip", 98431199,
                "4444b909b1621a051e58f761ec28679d53c1cee3d2e527b87fdd2c04271d8a05", "htdemucs",
                "e20259dc8847b55b5377fb6f983286744f9e4d2192ae294d51fa63c237ace714"),
        )
        fun get(id: AutoMixComponent) = all.first { it.id == id }
    }
}
