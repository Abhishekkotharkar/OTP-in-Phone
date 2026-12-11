package com.multi.encription.sms.database

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index

@Entity(tableName = "sms_part_events", primaryKeys = ["smsId", "partIndex", "kind"],
    foreignKeys = [ForeignKey(entity = SmsEntity::class, parentColumns = ["id"],
        childColumns = ["smsId"], onDelete = ForeignKey.CASCADE)], indices = [Index("smsId")])
data class SmsPartEvent(val smsId: Long, val partIndex: Int, val kind: String, val succeeded: Boolean)
