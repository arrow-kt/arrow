package arrow.optics.plugin.fir

import org.jetbrains.kotlin.fir.declarations.utils.isInlineOrValue
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol

internal actual val FirRegularClassSymbol.isValueCompat: Boolean
    get() = isInlineOrValue
