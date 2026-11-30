package com.stash.core.data.weblink.account

import com.stash.core.data.weblink.SpaceDevice
import com.stash.core.data.weblink.SyncEnvelope
import kotlinx.serialization.Serializable

/*
 * The account routes' bodies and answers (MP3APK `infra/sync-worker/README.md` "Accounts"). Every proof (`authKey`,
 * `recAuth`) and the ticket are 32 bytes in base64url; the server keeps only their SHA-256. Absent optionals are left out,
 * never sent as null (the sync JSON's rule).
 */

/** `POST /v1/account/start` → the parameters to derive with. The same shape for a name with no account. */
@Serializable
data class AccountStart(val kdf: AccountKdf)

@Serializable
data class AccountNameBody(val name: String)

/** The listening choice as a device sends it: the answer and the version of the wording that was shown. */
@Serializable
data class RecordChoice(val on: Boolean, val wording: String)

/** The listening choice as the account keeps it. */
@Serializable
data class AccountRecord(val on: Boolean, val at: Long = 0, val wording: String = "")

/** A device that signs up or signs in: it names its own type and the hash of the token it will call with. */
@Serializable
data class NewDevice(val id: String, val type: String, val pub: String, val tokenHash: String, val labelCt: SyncEnvelope? = null)

/** `space.create`: a new space with this one device; its label and the account's envelope are of epoch 1. */
@Serializable
data class NewSpace(val id: String, val device: NewDevice)

/** Where the account lives: a new space ([create]) or the one the caller is in ([id]), never both. */
@Serializable
data class AccountSpace(val create: NewSpace? = null, val id: String? = null)

/** `POST /v1/account`. */
@Serializable
data class AccountCreateBody(
    val name: String,
    val kdf: AccountKdf,
    val authKey: String,
    val vaultPw: AccountVault,
    val pub: String,
    val recAuth: String? = null,
    val vaultRc: AccountVault? = null,
    val record: RecordChoice? = null,
    val envelope: SyncEnvelope,
    val space: AccountSpace,
)

@Serializable
data class AccountCreated(val name: String, val spaceId: String, val epoch: Int, val keyEpoch: Int = 1, val createdAt: Long = 0, val expiresAt: Long = 0)

/** `POST /v1/account/login`: exactly one of [authKey] and [recAuth]. */
@Serializable
data class AccountLoginBody(val name: String, val authKey: String? = null, val recAuth: String? = null, val device: NewDevice)

/**
 * What a sign-in hands a device: the vault its proof opens, the account's key envelope of the current epoch, its envelopes
 * of earlier epochs that still seal stored data, and a ticket to join with. [envelope] and [ticket] are null only while a
 * "sign out everywhere" has reached the account and not yet the space.
 */
@Serializable
data class AccountLogin(
    val vault: AccountVault,
    val envelope: SyncEnvelope? = null,
    val older: List<SyncEnvelope> = emptyList(),
    val epoch: Int? = null,
    val spaceId: String,
    val pub: String,
    /** Which account key pair [pub] is, and when the password last changed: the device stores the account with the space in one step. */
    val keyEpoch: Int? = null,
    val pwChangedAt: Long? = null,
    val ticket: String? = null,
    val record: AccountRecord? = null,
    val recovery: Boolean = false,
)

/** `POST /v1/spaces/{sid}/join`. */
@Serializable
data class TicketJoinBody(val ticket: String, val labelCt: SyncEnvelope)

/** `GET /v1/account`: what the account page shows. */
@Serializable
data class AccountInfo(
    val name: String,
    val createdAt: Long = 0,
    val expiresAt: Long = 0,
    val record: AccountRecord? = null,
    val recovery: Boolean = false,
    val keyEpoch: Int = 1,
    val pwChangedAt: Long = 0,
    val spaceId: String = "",
    val devices: List<SpaceDevice> = emptyList(),
)

/** `PUT /v1/account/password`. */
@Serializable
data class AccountPasswordBody(val kdf: AccountKdf, val authKey: String, val vaultPw: AccountVault)

@Serializable
data class PasswordChanged(val pwChangedAt: Long = 0)

/** `PUT /v1/account/recovery`. */
@Serializable
data class AccountRecoveryBody(val recAuth: String, val vaultRc: AccountVault)

/** `POST /v1/account/reset` (sign out everywhere): [keep] must be the caller. */
@Serializable
data class AccountResetBody(
    val pub: String,
    val kdf: AccountKdf,
    val authKey: String,
    val vaultPw: AccountVault,
    val recAuth: String? = null,
    val vaultRc: AccountVault? = null,
    val envelope: SyncEnvelope,
    val keep: String,
)

@Serializable
data class AccountResetDone(val keyEpoch: Int, val removed: Int = 0, val pwChangedAt: Long = 0)

@Serializable
data class RecordSet(val record: AccountRecord)

/** `DELETE /v1/account`. */
@Serializable
data class AccountDeleteBody(val authKey: String)

/** `GET /v1/spaces/{sid}` → `account`, only in an account's space. */
@Serializable
data class SpaceAccount(val name: String, val keyEpoch: Int = 1, val pwChangedAt: Long = 0)
