package w2t.archive

import java.io.File
import w2t.cloud.CloudDocument
import w2t.cloud.CloudDocuments
import w2t.drive.ReadbackUnavailable

/** During attach, the catalog is read before the upload queue can resume. Reading a newly
 * accepted index normally would fill TDLib's cache and prevent its first independent check.
 * The pending marker names only an exact locally submitted index in this account and drive.
 * It is deliberately not a locator and can never be used as evidence of a successful read. */
internal class PublicationDocuments(
    private val source: CloudDocuments,
    private val locator: suspend (String) -> String,
    private val proof: (String) -> String?,
    private val checkpoint: (String, String) -> Unit,
    private val current: () -> Boolean,
    private val active: () -> Boolean
) : CloudDocuments by source {
    private companion object {
        const val PENDING_INDEX = "awaiting-index-readback"
    }

    override suspend fun uploadIndex(label: String, file: File) {
        check(active())
        if (proof(label) == null) checkpoint(label, PENDING_INDEX)
        check(active())
        source.uploadIndex(label, file)
    }

    override suspend fun snapshot(): List<CloudDocument> = source.snapshot().map { item ->
        if (item.kind != "index-v1" || proof(item.label) != PENDING_INDEX) item
        else CloudDocument(item.label, item.bytes, item.kind) { destination ->
            try {
                // The authenticated drive is current during attach, before activation.
                readVerified(item.label, destination, current)
            } catch (_: ReadbackUnavailable) {
                // Existing TDLib bytes can serve the catalog only. Keep the marker so
                // register() still requires independent evidence before issuing a receipt.
                check(current() && !destination.exists())
                item.download(destination)
            }
        }
    }

    override suspend fun readBack(label: String, destination: File) =
        readVerified(label, destination, active)

    private suspend fun readVerified(label: String, destination: File, valid: () -> Boolean) {
        check(valid())
        val before = locator(label)
        check(before != PENDING_INDEX && before.isNotEmpty())
        if (proof(label) == before) {
            source.download(label, destination)
        } else {
            // BoundDrive verifies the full plaintext digest and chatLocator binds it to label.
            source.readBack(label, destination)
            check(valid() && locator(label) == before && valid())
            checkpoint(label, before)
        }
    }
}
