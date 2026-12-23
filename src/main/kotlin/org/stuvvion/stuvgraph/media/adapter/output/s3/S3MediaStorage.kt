package org.stuvvion.stuvgraph.media.adapter.output.s3

import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.time.Duration
import kotlinx.coroutines.future.await
import org.stuvvion.stuvgraph.media.application.MediaStorage
import org.stuvvion.stuvgraph.media.application.StoredObject
import software.amazon.awssdk.core.async.AsyncRequestBody
import software.amazon.awssdk.core.async.AsyncResponseTransformer
import software.amazon.awssdk.services.s3.S3AsyncClient
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.HeadObjectRequest
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request
import software.amazon.awssdk.services.s3.model.NoSuchKeyException
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import software.amazon.awssdk.services.s3.model.S3Exception
import software.amazon.awssdk.services.s3.model.ServerSideEncryption
import software.amazon.awssdk.services.s3.presigner.S3Presigner
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest

/** Bucket privado; credenciales = rol IAM de la instancia. Cifrado en reposo SSE-S3 exigido en cada subida. */
class S3MediaStorage(private val client: S3AsyncClient?, private val presigner: S3Presigner?, private val bucket: String) : MediaStorage {
    override val configured: Boolean get() = client != null && presigner != null && bucket.isNotBlank()

    override fun presignUpload(key: String, contentType: String, ttl: Duration): URI {
        val put = PutObjectRequest.builder().bucket(bucket).key(key).contentType(contentType).serverSideEncryption(ServerSideEncryption.AES256).build()
        return presigner!!.presignPutObject(PutObjectPresignRequest.builder().signatureDuration(ttl).putObjectRequest(put).build()).url().toURI()
    }

    override fun presignDownload(key: String, fileName: String, contentType: String, inline: Boolean, ttl: Duration): URI {
        val disposition = (if (inline) "inline" else "attachment") + "; filename*=UTF-8''" + URLEncoder.encode(fileName, StandardCharsets.UTF_8).replace("+", "%20")
        val get = GetObjectRequest.builder().bucket(bucket).key(key).responseContentType(contentType).responseContentDisposition(disposition)
            .responseCacheControl("public, max-age=3000").build()
        return presigner!!.presignGetObject(GetObjectPresignRequest.builder().signatureDuration(ttl).getObjectRequest(get).build()).url().toURI()
    }

    override suspend fun head(key: String): StoredObject? = try {
        val r = client!!.headObject(HeadObjectRequest.builder().bucket(bucket).key(key).build()).await()
        StoredObject(r.contentLength(), r.contentType())
    } catch (e: Exception) {
        val cause = (e as? java.util.concurrent.CompletionException)?.cause ?: e
        if (cause is NoSuchKeyException || (cause is S3Exception && cause.statusCode() == 404)) null else throw cause
    }

    override suspend fun put(key: String, bytes: ByteArray, contentType: String) {
        val req = PutObjectRequest.builder().bucket(bucket).key(key).contentType(contentType).contentLength(bytes.size.toLong())
            .serverSideEncryption(ServerSideEncryption.AES256).build()
        client!!.putObject(req, AsyncRequestBody.fromBytes(bytes)).await()
    }

    override suspend fun download(key: String, target: Path) {
        client!!.getObject(GetObjectRequest.builder().bucket(bucket).key(key).build(), AsyncResponseTransformer.toFile<software.amazon.awssdk.services.s3.model.GetObjectResponse>(target)).await()
    }

    override suspend fun deletePrefix(prefix: String) {
        do {
            val page = client!!.listObjectsV2(ListObjectsV2Request.builder().bucket(bucket).prefix(prefix).build()).await()
            page.contents().forEach { delete(it.key()) }
        } while (page.isTruncated)
    }

    override suspend fun delete(key: String) {
        client!!.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(key).build()).await()
    }
}
