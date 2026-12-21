package w2t.cloud

import java.io.File

interface CloudDocuments {
    suspend fun labels(): List<String>
    suspend fun upload(label: String, file: File)
    suspend fun download(label: String, destination: File)
}
