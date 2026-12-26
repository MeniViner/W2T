package w2t.cloud

import java.io.File

class CloudDocument(
    val label: String,
    val bytes: Long?,
    val kind: String,
    val download: suspend (File) -> Unit
)

interface CloudDocuments {
    suspend fun snapshot(): List<CloudDocument> = labels().map { label ->
        CloudDocument(label, null, "") { download(label, it) }
    }
    suspend fun uploadTranscript(label: String, file: File) = upload(label, file)
    suspend fun uploadStreamedTranscript(label: String, file: File) = uploadTranscript(label, file)
    suspend fun readBack(label: String, destination: File) = download(label, destination)
    suspend fun uploadIndex(label: String, file: File) = upload(label, file)

    suspend fun labels(): List<String>
    suspend fun upload(label: String, file: File)
    suspend fun download(label: String, destination: File)
}
