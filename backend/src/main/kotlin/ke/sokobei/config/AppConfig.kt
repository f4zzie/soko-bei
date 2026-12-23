package ke.sokobei.config

import io.ktor.server.config.ApplicationConfig
import java.math.BigDecimal

data class CassandraConfig(
    val contactPoints: List<String> = listOf("localhost:9042"),
    val localDc: String = "datacenter1",
    val keyspace: String = "soko_bei",
    /** "dc:rf,dc:rf" — rendered into a NetworkTopologyStrategy replication map. */
    val replication: String = "datacenter1:1",
    val startupTimeoutSeconds: Long = 120,
) {
    fun replicationCql(): String {
        val entries = replication.split(",").map { it.trim() }.filter { it.isNotEmpty() }.map {
            val (dc, rf) = it.split(":").map(String::trim)
            require(dc.matches(Regex("[A-Za-z0-9_\\-]+")) && rf.toInt() > 0) { "Bad replication entry '$it'" }
            "'$dc': $rf"
        }
        require(entries.isNotEmpty()) { "replication must not be empty" }
        return "{'class': 'NetworkTopologyStrategy', ${entries.joinToString(", ")}}"
    }
}

data class MongoConfig(val uri: String = "mongodb://localhost:27017", val database: String = "soko_bei")

data class AppConfig(
    val cassandra: CassandraConfig = CassandraConfig(),
    val mongo: MongoConfig = MongoConfig(),
    val devMode: Boolean = false,
    val jwtSecret: String = "change-me-change-me-change-me-change-me",
    val jwtIssuer: String = "soko-bei",
    val otpSecret: String = "change-me-otp",
    val adminToken: String = "",
    val reportMaxAgeDays: Int = 14,
    val minPricePerKg: BigDecimal = BigDecimal(1),
    val maxPricePerKg: BigDecimal = BigDecimal(100_000),
    val consentVersion: Int = 1,
    val reportsPerHour: Int = 30,
    val otpRequestsPer15Min: Int = 3,
    val jobsEnabled: Boolean = true,
    val smsProvider: String = "console",
    /**
     * Phone prefixes (E.164) that may log in with the fixed DEV_MODE code. Everything else needs a real code,
     * even in DEV_MODE, so a public demo server cannot be used to sign in as a real phone number.
     */
    val devOtpPhones: List<String> = DEFAULT_DEV_OTP_PHONES,
    /** Bearer token for GET /metrics. Empty disables the endpoint (404). */
    val metricsToken: String = "",
) {
    /** True when [phoneE164] may use the fixed DEV_MODE code. Always false outside DEV_MODE. */
    fun devOtpAllowed(phoneE164: String): Boolean = devMode && devOtpPhones.any { phoneE164.startsWith(it) }

    /**
     * Refuses unsafe settings outside DEV_MODE: default or short (< 32 chars) JWT/OTP secrets, or a short admin token.
     * An empty ADMIN_TOKEN is allowed: it disables the admin API.
     */
    fun requireSafeForProduction() {
        if (devMode) return requireSafeDevMode()
        val problems = buildList {
            if (jwtSecret in KNOWN_DEFAULT_SECRETS || jwtSecret.length < MIN_SECRET_LENGTH)
                add("JWT_SECRET must be set to a non-default value of at least $MIN_SECRET_LENGTH characters")
            if (otpSecret in KNOWN_DEFAULT_SECRETS || otpSecret.length < MIN_SECRET_LENGTH)
                add("OTP_SECRET must be set to a non-default value of at least $MIN_SECRET_LENGTH characters")
            if (adminToken.isNotEmpty() && adminToken.length < MIN_SECRET_LENGTH)
                add("ADMIN_TOKEN must be at least $MIN_SECRET_LENGTH characters when set (or leave it empty to disable the admin API)")
            if (metricsToken.isNotEmpty() && metricsToken.length < MIN_SECRET_LENGTH)
                add("METRICS_TOKEN must be at least $MIN_SECRET_LENGTH characters when set (or leave it empty to disable /metrics)")
        }
        if (problems.isNotEmpty()) {
            throw IllegalStateException("Refusing to start with DEV_MODE=false: " + problems.joinToString("; "))
        }
    }

    /**
     * DEV_MODE is allowed on a shared demo server, so the fixed code must stay limited to synthetic numbers:
     * every allow-list entry must be a Kenyan mobile prefix with at least [MIN_DEV_PREFIX_DIGITS] digits after +254
     * (at most 100,000 numbers each), and DEV_MODE may only run with the console SMS sender.
     */
    private fun requireSafeDevMode() {
        val problems = buildList {
            devOtpPhones.filterNot { it.matches(DEV_PREFIX) }.forEach {
                add("DEV_OTP_PHONES entry '$it' must be +254 followed by at least $MIN_DEV_PREFIX_DIGITS digits")
            }
            if (smsProvider.lowercase() != "console") add("DEV_MODE=true is only allowed with SMS_PROVIDER=console")
        }
        if (problems.isNotEmpty()) {
            throw IllegalStateException("Refusing to start with DEV_MODE=true: " + problems.joinToString("; "))
        }
    }

    companion object {
        const val MIN_SECRET_LENGTH = 32
        const val MIN_DEV_PREFIX_DIGITS = 5
        private val DEV_PREFIX = Regex("\\+254[17]\\d{${MIN_DEV_PREFIX_DIGITS - 1},8}")

        /**
         * The synthetic ranges the demo tooling uses: 0700002000-0700002099 (large-dataset loader)
         * and 0700900100-0700900109 (scripts/seed-demo.sh).
         */
        val DEFAULT_DEV_OTP_PHONES = listOf("+2547000020", "+25470090010")

        /** Every placeholder value that ships in application.conf, docker-compose.yml or .env.example. */
        val KNOWN_DEFAULT_SECRETS = setOf(
            "change-me-change-me-change-me-change-me", "change-me-otp",
            "dev-only-secret-change-me-dev-only-secret", "dev-only-otp-secret-change-me",
        )

        fun from(config: ApplicationConfig): AppConfig {
            fun str(path: String) = config.property("soko.$path").getString()
            fun opt(path: String) = config.propertyOrNull("soko.$path")?.getString()
            return AppConfig(
                cassandra = CassandraConfig(
                    contactPoints = str("cassandra.contact_points").split(",").map { it.trim() },
                    localDc = str("cassandra.local_dc"),
                    keyspace = str("cassandra.keyspace"),
                    replication = str("cassandra.replication"),
                    startupTimeoutSeconds = str("cassandra.startup_timeout_seconds").toLong(),
                ),
                mongo = MongoConfig(str("mongo.uri"), str("mongo.database")),
                devMode = str("dev_mode").toBoolean(),
                jwtSecret = str("jwt_secret"),
                otpSecret = str("otp_secret"),
                adminToken = str("admin_token"),
                reportMaxAgeDays = str("report_max_age_days").toInt(),
                minPricePerKg = BigDecimal(str("min_price_per_kg")),
                maxPricePerKg = BigDecimal(str("max_price_per_kg")),
                consentVersion = str("consent_version").toInt(),
                reportsPerHour = str("reports_per_hour").toInt(),
                otpRequestsPer15Min = str("otp_requests_per_15min").toInt(),
                jobsEnabled = str("jobs_enabled").toBoolean(),
                smsProvider = str("sms_provider"),
                devOtpPhones = opt("dev_otp_phones")?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() } ?: DEFAULT_DEV_OTP_PHONES,
                metricsToken = opt("metrics_token") ?: "",
            )
        }
    }
}
