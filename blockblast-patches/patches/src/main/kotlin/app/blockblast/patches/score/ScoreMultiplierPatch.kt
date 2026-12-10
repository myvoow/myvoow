/*
 * Block Blast patches (Morphe). Licensed under the GNU General Public License v3.0.
 */
package app.blockblast.patches.score

import app.blockblast.patches.shared.Constants.COMPATIBILITY_BLOCK_BLAST
import app.blockblast.patches.shared.Constants.EXTENSION
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.resourcePatch
import org.w3c.dom.Element

private const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
private const val INIT_PROVIDER = "app.blockblast.extension.ModInit"

/** Declares the provider that starts the extension when the app starts. */
private val initProviderPatch = resourcePatch {
    compatibleWith(COMPATIBILITY_BLOCK_BLAST)

    execute {
        document("AndroidManifest.xml").use { document ->
            val manifest = document.documentElement
            val packageName = manifest.getAttribute("package")
            val application = manifest.getElementsByTagName("application").item(0) as Element

            val providers = application.getElementsByTagName("provider")
            val present = (0 until providers.length).any {
                (providers.item(it) as Element).getAttributeNS(ANDROID_NS, "name") == INIT_PROVIDER
            }
            if (present) return@use

            document.createElement("provider").apply {
                setAttributeNS(ANDROID_NS, "android:name", INIT_PROVIDER)
                setAttributeNS(ANDROID_NS, "android:authorities", "$packageName.blockblastpatches")
                setAttributeNS(ANDROID_NS, "android:exported", "false")
                application.appendChild(this)
            }
        }
    }
}

@Suppress("unused")
val scoreMultiplierPatch = bytecodePatch(
    name = "Score multiplier",
    description = "Adds a hidden panel to multiply the points you score (x1 by default). " +
        "Tap the top right corner of the screen 5 times within 2 seconds to open it. " +
        "The multiplier is saved and the best score is kept from the multiplied score.",
    default = true,
) {
    compatibleWith(COMPATIBILITY_BLOCK_BLAST)

    dependsOn(initProviderPatch)

    // All the work happens in the extension: the game logic is in the Cocos JS, reached at runtime.
    extendWith(EXTENSION)

    execute { }
}
