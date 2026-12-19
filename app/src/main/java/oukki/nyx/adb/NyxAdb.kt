package oukki.nyx.adb

import android.content.Context
import android.os.Build
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import java.io.File
import java.io.IOException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.math.BigInteger
import java.util.Date
import java.util.Random
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder

class NyxConnectionManager(context: Context) : AbsAdbConnectionManager() {
    private val privateKey: PrivateKey
    private val certificate: Certificate

    init {
        setApi(Build.VERSION.SDK_INT)
        // Connect timeout only (handshake). Does NOT limit open shell streams / dd.
        setTimeout(30, TimeUnit.SECONDS)

        val keyFile = File(context.filesDir, "adb_key.pk8")
        val certFile = File(context.filesDir, "adb_cert.der")
        val identity = loadIdentity(keyFile, certFile) ?: generateIdentity().also { (key, cert) ->
            keyFile.writeBytes(key.encoded)
            certFile.writeBytes(cert.encoded)
        }
        privateKey = identity.first
        certificate = identity.second
    }

    override fun getPrivateKey(): PrivateKey = privateKey
    override fun getCertificate(): Certificate = certificate
    override fun getDeviceName(): String = "NyxADB"

    private fun loadIdentity(keyFile: File, certFile: File): Pair<PrivateKey, Certificate>? {
        if (!keyFile.exists() || !certFile.exists()) return null
        return try {
            val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
            val cert = certFile.inputStream().use { CertificateFactory.getInstance("X.509").generateCertificate(it) }
            Pair(key, cert)
        } catch (e: Exception) {
            null
        }
    }

    private fun generateIdentity(): Pair<PrivateKey, Certificate> {
        val generator = KeyPairGenerator.getInstance("RSA")
        generator.initialize(2048, SecureRandom.getInstance("SHA1PRNG"))
        val keyPair = generator.generateKeyPair()
        val notBefore = Date()
        val notAfter = Date(System.currentTimeMillis() + 10L * 365L * 24L * 3600L * 1000L)
        val name = X500Name("CN=NyxADB")
        val serial = BigInteger.valueOf(Random().nextLong() and Long.MAX_VALUE)
        val builder = JcaX509v3CertificateBuilder(name, serial, notBefore, notAfter, name, keyPair.public)
        val signer = JcaContentSignerBuilder("SHA512withRSA").build(keyPair.private)
        val cert = JcaX509CertificateConverter().getCertificate(builder.build(signer))
        return Pair(keyPair.private, cert)
    }
}

object NyxAdb {
    const val SELF_HOST = "127.0.0.1"

    @Volatile
    private var instance: NyxConnectionManager? = null

    /**
     * How many interactive shell bridges currently hold an open AdbStream.
     * While > 0, [disconnect] is a no-op — otherwise MainActivity "check key"
     * would tear down a live dd/flash session.
     */
    private val liveShells = AtomicInteger(0)

    fun acquireShell() {
        liveShells.incrementAndGet()
    }

    fun releaseShell() {
        liveShells.updateAndGet { n -> if (n > 0) n - 1 else 0 }
    }

    fun hasLiveShell(): Boolean = liveShells.get() > 0

    fun manager(context: Context): NyxConnectionManager {
        instance?.let { return it }
        synchronized(this) {
            instance?.let { return it }
            val created = NyxConnectionManager(context.applicationContext)
            instance = created
            return created
        }
    }

    @Synchronized
    fun ensureConnected(context: Context) {
        val app = context.applicationContext
        val m = manager(app)
        if (m.isConnected) return

        val ports = linkedSetOf<Int>()
        readTcpPort()?.let { ports.add(it) }
        ports.add(5555)
        ports.add(5037)

        var last: Exception? = null
        for (port in ports) {
            try {
                m.connect(SELF_HOST, port)
                if (m.isConnected) return
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: IOException(app.getString(R.string.err_connect))
    }

    /**
     * Drop the shared adbd connection.
     * Refuses to disconnect while an interactive terminal shell is alive —
     * that would SIGPIPE a running dd and corrupt partitions.
     */
    @Synchronized
    fun disconnect(context: Context) {
        if (liveShells.get() > 0) return
        try {
            manager(context).disconnect()
        } catch (_: Exception) {
        }
    }

    /** Force-drop even with live shells. Only for process teardown. */
    @Synchronized
    fun forceDisconnect(context: Context) {
        try {
            manager(context).disconnect()
        } catch (_: Exception) {
        }
    }

    private fun readTcpPort(): Int? {
        return try {
            val pb = ProcessBuilder("/system/bin/getprop", "service.adb.tcp.port")
            pb.redirectErrorStream(true)
            val proc = pb.start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor()
            out.toIntOrNull()?.takeIf { it in 1..65535 }
        } catch (_: Exception) {
            null
        }
    }

    fun service(context: Context, destination: String): String {
        ensureConnected(context)
        val stream = manager(context).openStream(destination)
        try {
            return String(stream.openInputStream().readBytes(), Charsets.UTF_8).trim()
        } finally {
            try { stream.close() } catch (_: Exception) {}
        }
    }

    fun shell(context: Context, command: String): String = service(context, "shell:$command")
}
