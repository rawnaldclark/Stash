package com.stash.core.ui.caratulas

import androidx.annotation.StringRes
import com.stash.core.ui.R

/** The four families the picker groups the catalog's transitions by. */
enum class CaratulasFamily(val labelRes: Int) {
    FUNDIDOS(R.string.caratulas_family_fundidos),
    DESPLAZAMIENTOS(R.string.caratulas_family_desplazamientos),
    ROTACION_3D(R.string.caratulas_family_rotacion),
    COMPUESTOS(R.string.caratulas_family_compuestos),
}

/**
 * The catalog of cover ("carátulas") transitions — one global transition, chosen here, that
 * every surface plays: three fundidos, seven desplazamientos (pushes and slides), four 3D
 * rotations and six compuestos (mosaics, strips and reveals) — plus the four bidirectional
 * pair blocks (punto 2), each one picker choice that folds two related transitions: the pair
 * plays its forward member on a track advance and its backward member on a retreat. [FUNDIDO]
 * is the default; the blocks resolve through [member] once the hand-over's direction is known.
 *
 * The id is the persisted key ([com.stash.core.data.prefs.CaratulasTransitionPreference] stores
 * it); the duration is NOT part of a transition — it is the hand-over's own fixed intermediate
 * one (1.5 s, decoupled from any crossfade), passed in live by the renderer. [fromId] resolves a stored id, falling back to [DEFAULT] so an old or
 * unknown value never breaks the picker. The eight members folded into blocks stay resolvable
 * by id (an old stored choice keeps playing) while the picker lists only their blocks
 * ([inPicker]); [pairOwnerOf] points an old stored member at its block for the sheet's mark.
 */
enum class CaratulasTransition(
    val id: String,
    val family: CaratulasFamily,
    /** The forward and backward member of a pair block; null on a plain transition. */
    val pair: Pair<CaratulasTransition, CaratulasTransition>? = null,
) {
    FUNDIDO("fundido", CaratulasFamily.FUNDIDOS),
    FUNDIDO_ZOOM("fundido_zoom", CaratulasFamily.FUNDIDOS),
    FUNDIDO_DESENFOQUE("fundido_desenfoque", CaratulasFamily.FUNDIDOS),
    EMPUJE_ARRIBA("empuje_arriba", CaratulasFamily.DESPLAZAMIENTOS),
    EMPUJE_ABAJO("empuje_abajo", CaratulasFamily.DESPLAZAMIENTOS),
    EMPUJE_IZQUIERDA("empuje_izquierda", CaratulasFamily.DESPLAZAMIENTOS),
    EMPUJE_DERECHA("empuje_derecha", CaratulasFamily.DESPLAZAMIENTOS),
    DIAPOSITIVA("diapositiva", CaratulasFamily.DESPLAZAMIENTOS),
    DIAPOSITIVA_PARALAJE("diapositiva_paralaje", CaratulasFamily.DESPLAZAMIENTOS),
    DIAPOSITIVA_DIAGONAL("diapositiva_diagonal", CaratulasFamily.DESPLAZAMIENTOS),
    CUBO("cubo", CaratulasFamily.ROTACION_3D),
    ROTACION_360("rotacion_360", CaratulasFamily.ROTACION_3D),
    VOLTEO_HORIZONTAL("volteo_horizontal", CaratulasFamily.ROTACION_3D),
    VOLTEO_VERTICAL("volteo_vertical", CaratulasFamily.ROTACION_3D),
    MOSAICO("mosaico", CaratulasFamily.COMPUESTOS),
    FRAGMENTOS("fragmentos", CaratulasFamily.COMPUESTOS),
    FRANJAS("franjas", CaratulasFamily.COMPUESTOS),
    PERSIANA("persiana", CaratulasFamily.COMPUESTOS),
    REVELADO_CIRCULAR("revelado_circular", CaratulasFamily.COMPUESTOS),
    REVELADO_ESQUINA("revelado_esquina", CaratulasFamily.COMPUESTOS),

    // The four bidirectional pair blocks (punto 2): one picker choice each, both directions
    // inside. Declared after their members, whose ids stay resolvable for old stored values.
    FUNDIDO_PAREJA(
        "fundido_pareja",
        CaratulasFamily.FUNDIDOS,
        FUNDIDO to FUNDIDO_ZOOM,
    ),
    EMPUJE_VERTICAL(
        "empuje_vertical",
        CaratulasFamily.DESPLAZAMIENTOS,
        EMPUJE_ARRIBA to EMPUJE_ABAJO,
    ),
    EMPUJE_HORIZONTAL(
        "empuje_horizontal",
        CaratulasFamily.DESPLAZAMIENTOS,
        EMPUJE_IZQUIERDA to EMPUJE_DERECHA,
    ),
    DIAPOSITIVA_PAREJA(
        "diapositiva_pareja",
        CaratulasFamily.DESPLAZAMIENTOS,
        DIAPOSITIVA to DIAPOSITIVA_PARALAJE,
    ),
    ;

    /** The picker's name for this transition (or pair block). */
    @get:StringRes
    val labelRes: Int get() = when (this) {
        FUNDIDO -> R.string.caratulas_transition_fundido
        FUNDIDO_ZOOM -> R.string.caratulas_transition_fundido_zoom
        FUNDIDO_DESENFOQUE -> R.string.caratulas_transition_fundido_desenfoque
        EMPUJE_ARRIBA -> R.string.caratulas_transition_empuje_arriba
        EMPUJE_ABAJO -> R.string.caratulas_transition_empuje_abajo
        EMPUJE_IZQUIERDA -> R.string.caratulas_transition_empuje_izquierda
        EMPUJE_DERECHA -> R.string.caratulas_transition_empuje_derecha
        DIAPOSITIVA -> R.string.caratulas_transition_diapositiva
        DIAPOSITIVA_PARALAJE -> R.string.caratulas_transition_diapositiva_paralaje
        DIAPOSITIVA_DIAGONAL -> R.string.caratulas_transition_diapositiva_diagonal
        CUBO -> R.string.caratulas_transition_cubo
        ROTACION_360 -> R.string.caratulas_transition_rotacion_360
        VOLTEO_HORIZONTAL -> R.string.caratulas_transition_volteo_horizontal
        VOLTEO_VERTICAL -> R.string.caratulas_transition_volteo_vertical
        MOSAICO -> R.string.caratulas_transition_mosaico
        FRAGMENTOS -> R.string.caratulas_transition_fragmentos
        FRANJAS -> R.string.caratulas_transition_franjas
        PERSIANA -> R.string.caratulas_transition_persiana
        REVELADO_CIRCULAR -> R.string.caratulas_transition_revelado_circular
        REVELADO_ESQUINA -> R.string.caratulas_transition_revelado_esquina
        FUNDIDO_PAREJA -> R.string.caratulas_transition_fundido_pareja
        EMPUJE_VERTICAL -> R.string.caratulas_transition_empuje_vertical
        EMPUJE_HORIZONTAL -> R.string.caratulas_transition_empuje_horizontal
        DIAPOSITIVA_PAREJA -> R.string.caratulas_transition_diapositiva_pareja
    }

    /** A pair block resolves to the member its direction plays; a plain transition to itself. */
    fun member(forward: Boolean): CaratulasTransition = when {
        pair == null -> this
        forward -> pair.first
        else -> pair.second
    }

    /** Whether this entry is one of the four pair blocks. */
    val isPairBlock: Boolean get() = pair != null

    /** Whether the picker lists this entry: the blocks do; the eight folded members do not. */
    val inPicker: Boolean get() = this !in PickerHidden.pairMembers

    private object PickerHidden {
        val pairMembers: Set<CaratulasTransition> = entries
            .filter { it.pair != null }
            .flatMap { listOfNotNull(it.pair?.first, it.pair?.second) }
            .toSet()
    }

    companion object {
        /** The default and initial transition (id "fundido"). */
        val DEFAULT = FUNDIDO

        private val byId = entries.associateBy { it.id }

        /** Resolves a stored id, falling back to [DEFAULT] when unknown, blank or null. */
        fun fromId(id: String?): CaratulasTransition = byId[id?.trim()?.lowercase()] ?: DEFAULT

        /**
         * The pair block that owns [transition] as a member, or null: an old stored member id
         * (say "empuje_arriba") marks its block as the sheet's current choice.
         */
        fun pairOwnerOf(transition: CaratulasTransition): CaratulasTransition? =
            entries.firstOrNull { it.pair?.first == transition || it.pair?.second == transition }
    }
}
