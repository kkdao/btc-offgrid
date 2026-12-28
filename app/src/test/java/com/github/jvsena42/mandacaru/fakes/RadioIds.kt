package com.github.jvsena42.mandacaru.fakes

import com.github.jvsena42.mandacaru.domain.offgrid.RadioId

/** The Meshtastic radio with this number. */
fun mesh(number: Long): RadioId = RadioId.meshtastic(number)

/** The Meshtastic radio [more] numbers on, for a test that makes many of them. */
operator fun RadioId.plus(more: Int): RadioId = mesh(checkNotNull(meshtasticNumber).toLong() + more)
operator fun RadioId.plus(more: Long): RadioId = mesh(checkNotNull(meshtasticNumber).toLong() + more)
