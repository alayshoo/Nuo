package com.alayshoo.nuo.server

import android.content.Context
import java.io.File

/** In the app's private files, in the folder backups never copy. */
class PrivateSealedFile(context: Context, name: String) : DiskSealedFile(File(context.noBackupFilesDir, name))
