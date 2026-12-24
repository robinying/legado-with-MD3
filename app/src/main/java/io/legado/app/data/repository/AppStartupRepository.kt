package io.legado.app.data.repository

import io.legado.app.data.AppDatabase
import io.legado.app.domain.gateway.AppStartupGateway
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class AppStartupRepository(
    private val appDatabase: AppDatabase
) : AppStartupGateway {

    override suspend fun deleteNotShelfBooks() {
        withContext(Dispatchers.IO) {
            appDatabase.bookDao.deleteNotShelfBook()
        }
    }
}
