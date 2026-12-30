package app.voidhack.patches.applemusic

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.StringComparisonType
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.extensions.InstructionExtensions.replaceInstruction
import app.morphe.patcher.patch.BytecodePatchContext
import app.morphe.patcher.patch.ResourcePatchContext
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.resourcePatch
import app.morphe.patcher.string
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import org.w3c.dom.Element
import org.w3c.dom.Node

private data class CloneManifest(val packageName: String, val providers: Map<String, String>)

val appleMusicCloneSupportPatch = resourcePatch(
    name = "Apple Music clone support",
    description = "Use with Morphe's Clone app to install a separately signed copy alongside Apple Music.",
    default = false,
) {
    compatibleWith(appleMusicCompatibility)

    var cloneManifest: CloneManifest? = null
    dependsOn(bytecodePatch {
        finalize {
            val (clonePackage, providers) = cloneManifest ?: return@finalize
            val original = packageMetadata.packageName
            val artwork = "$original.provider.ArtworkProvider"
            val clonedArtwork = providers.getValue("$original.provider.ArtworkContentProvider")
            replaceStringConstant(artwork, clonedArtwork, "getArtworkUrl", "Lcom/apple/android/music/playback/model/LibraryMediaItem;")
            replaceStringConstant(artwork, clonedArtwork, "<clinit>", "Lcom/apple/android/music/provider/ArtworkContentProvider;")

            val fileProvider = "$original.provider"
            val clonedFileProvider = providers.getValue("androidx.core.content.FileProvider")
            replaceStringConstant(fileProvider, clonedFileProvider, "invokeSuspend")
            if (fileProvider != clonedFileProvider) {
                replaceStringConstant(
                    "content://$fileProvider/external_files/Android/data/$original/files/dummy.png",
                    "content://$clonedFileProvider/external_files/Android/data/$clonePackage/files/dummy.png",
                    "<init>",
                    optional = true,
                )
            }
        }
    })

    // Patcher finalizes in reverse execution order. This patch sorts before "Clone app",
    // so its finalizer sees the package name written by the cloner.
    finalize {
        val originalPackage = packageMetadata.packageName
        cloneManifest = null
        document("AndroidManifest.xml").use { manifest ->
            val root = manifest.documentElement
            val packageName = root.getAttribute("package")
            if (packageName.isEmpty() || packageName == originalPackage) return@use
            val providers = root.getElementsByTagName("provider")
            val authorities = (0 until providers.length).associate { index ->
                val provider = providers.item(index) as Element
                provider.getAttribute("android:name") to provider.getAttribute("android:authorities")
            }
            cloneManifest = CloneManifest(packageName, authorities)

            if (root.getAttribute("android:sharedUserId") == "com.apple.android") {
                root.removeAttribute("android:sharedUserId")
                root.removeAttribute("android:sharedUserLabel")
                root.removeAttribute("android:sharedUserMaxSdkVersion")
            }
        }
        if (cloneManifest == null) return@finalize

        qualifyRelativeLayoutBehaviors(originalPackage)
    }
}

private fun BytecodePatchContext.replaceStringConstant(
    original: String,
    replacement: String,
    methodName: String,
    owner: String? = null,
    optional: Boolean = false,
) {
    if (original == replacement) return
    require(replacement.isNotBlank()) { "Missing provider authority for $original" }
    val fingerprint = Fingerprint(
        definingClass = owner,
        name = methodName,
        filters = listOf(string(original, StringComparisonType.EQUALS)),
    )
    val matches = if (optional) fingerprint.matchAllOrNull() ?: return else fingerprint.matchAll()
    val match = matches.single()
    val index = match.instructionMatches.single().index
    val register = match.method.getInstruction<OneRegisterInstruction>(index).registerA
    match.method.replaceInstruction(index, "const-string v$register, \"$replacement\"")
}

private fun ResourcePatchContext.qualifyRelativeLayoutBehaviors(originalPackage: String) {
    val relativeBehavior = Regex("""layout_behavior\s*=\s*["']\.""")
    // The tablet finalizer can move layouts. decode() lists the current paths, including new variants.
    for (path in decode("res/layout*/*.xml")) {
        val file = get(path, false)
        if (!file.isFile) continue
        val bytes = file.readBytes()
        val isPlainXml = bytes.firstOrNull()?.toInt()?.toChar() == '<'
        if (isPlainXml && !relativeBehavior.containsMatchIn(bytes.decodeToString())) continue

        document(path).use { doc ->
            qualifyElement(doc.documentElement, originalPackage)
        }
    }
}

private fun qualifyElement(element: Element, originalPackage: String) {
    val attributes = element.attributes
    for (i in 0 until attributes.length) {
        val attr = attributes.item(i)
        val localName = attr.localName ?: attr.nodeName.substringAfter(':')
        if (localName == "layout_behavior") {
            val value = attr.nodeValue
            if (value != null && value.startsWith(".")) {
                attr.nodeValue = originalPackage + value
            }
        }
    }
    var child: Node? = element.firstChild
    while (child != null) {
        if (child is Element) {
            qualifyElement(child, originalPackage)
        }
        child = child.nextSibling
    }
}
