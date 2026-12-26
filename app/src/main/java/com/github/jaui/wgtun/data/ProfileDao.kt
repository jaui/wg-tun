package com.github.jaui.wgtun.data

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import androidx.room.SkipQueryVerification
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/**
 * Storage for saved connections.
 *
 * Deliberately plain: there is no "active" column, because only one profile can run at a time
 * and a per-row flag could contradict itself. [ProfileRepository] holds that pointer instead.
 *
 * The `observe*` methods return [Flow], so the UI reflects an import or a rename without having
 * to be told to reload.
 */
@Dao
interface ProfileDao {

    /**
     * `COLLATE NOCASE` so "office" does not sort after "Zebra" — the profile switcher is a
     * human-facing list, not a byte ordering.
     */
    @Query("SELECT * FROM profiles ORDER BY name COLLATE NOCASE")
    fun observeAll(): Flow<List<Profile>>

    /** Emits null once the profile is deleted, which the UI uses to fall back to another one. */
    @Query("SELECT * FROM profiles WHERE id = :id")
    fun observe(id: Long): Flow<Profile?>

    @Query("SELECT * FROM profiles WHERE id = :id")
    suspend fun byId(id: Long): Profile?

    /** The fallback when no profile is active, or the active one has just been deleted. */
    @Query("SELECT * FROM profiles ORDER BY name COLLATE NOCASE LIMIT 1")
    suspend fun first(): Profile?

    /** Used to decide whether a legacy migration still has anything to do. */
    @Query("SELECT COUNT(*) FROM profiles")
    suspend fun count(): Int

    /**
     * Whether a profile has ever been stored, including ones that are gone again: 0 if not.
     *
     * SQLite keeps the highest id of an `AUTOINCREMENT` table in a table of its own, which Room
     * does not know about and therefore cannot check.
     */
    @SkipQueryVerification
    @Query("SELECT COUNT(*) FROM sqlite_sequence WHERE name = 'profiles' AND seq > 0")
    suspend fun everInserted(): Int

    /** @return the generated row id */
    @Insert
    suspend fun insert(profile: Profile): Long

    @Update
    suspend fun update(profile: Profile)

    @Delete
    suspend fun delete(profile: Profile)
}
