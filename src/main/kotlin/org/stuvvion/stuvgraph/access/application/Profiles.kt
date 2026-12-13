package org.stuvvion.stuvgraph.access.application

/** Nombre y correo de la persona que usa el panel (nunca el identificador interno). */
data class Profile(val name: String, val email: String)

/** Datos de perfil de la persona autenticada. Si no se pueden obtener, el panel muestra el correo. */
interface ProfileDirectory {
    suspend fun forBearer(subject: String, bearer: String): Profile?
}
