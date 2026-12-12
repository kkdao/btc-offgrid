package com.github.jvsena42.mandacaru.presentation.ui.screens.transaction

import com.github.jvsena42.mandacaru.data.wallet.BuiltSend
import com.github.jvsena42.mandacaru.data.wallet.OutputKind
import com.github.jvsena42.mandacaru.domain.scan.DecodedTransaction

/**
 * [this], already found to be [built] signed, with what only that build can tell: the fee,
 * from its own coins and not the QR, and which outputs come back to the wallet. Unchanged when
 * nothing was built here.
 */
internal fun DecodedTransaction.builtAs(built: BuiltSend?): DecodedTransaction {
    if (built == null) return this
    return copy(
        feeSats = built.feeSats,
        feeRateSatVb = built.feeSats.toDouble() / vsize,
        outputs = outputs.mapIndexed { i, out ->
            out.copy(isOwn = built.outputs.getOrNull(i)?.let { it.kind != OutputKind.RECIPIENT } == true)
        },
        isBuiltHere = true,
    )
}
