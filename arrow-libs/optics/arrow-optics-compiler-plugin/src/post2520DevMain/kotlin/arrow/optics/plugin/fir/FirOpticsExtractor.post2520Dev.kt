package arrow.optics.plugin.fir

import org.jetbrains.kotlin.fir.declarations.utils.isValue
import org.jetbrains.kotlin.fir.symbols.impl.FirRegularClassSymbol

internal actual val FirRegularClassSymbol.isValueCompat: Boolean
    get() = isValue
