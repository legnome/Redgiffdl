package fr.perso.redgifsdl

import java.text.Normalizer

/** Noms de comptes / actrices / youtubeurs : comparaison et suggestion depuis un titre. */
object Names {

    /**
     * Clé de comparaison : sans accents ni majuscules ni ponctuation.
     * "Madelaine Rousset", "madelaine_rousset" et "MadelaineRousset" donnent la même clé.
     */
    fun key(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("""\p{M}+"""), "").lowercase().filter { it.isLetterOrDigit() }

    private val SEPARATOR = Regex("""\s[-–—|:]\s|_\s""")

    /**
     * Nom en tête d'un titre « Nom Prénom - reste du titre » (2 à 4 mots, sans chiffre), sinon null.
     * Les titres commençant par @ (X/Twitter) donnent le @pseudo.
     */
    fun guessFromTitle(title: String): String? {
        val t = title.trim()
        if (t.startsWith("@")) return t.takeWhile { !it.isWhitespace() }.takeIf { it.length > 2 }
        val parts = SEPARATOR.split(t, 2)
        if (parts.size < 2) return null
        val head = parts[0].trim()
        val words = head.split(Regex("""\s+""")).filter { it.isNotEmpty() }
        if (words.size !in 2..4 || head.length > 40) return null
        if (!words.all { w -> w.all { it.isLetter() || it == '\'' || it == '’' || it == '-' || it == '.' } }) return null
        return words.joinToString(" ") { w -> if (w.none { it.isUpperCase() }) w.replaceFirstChar { it.uppercase() } else w }
    }

    /** "Titre [id] (1).mp4" -> "Titre" (sans extension, identifiant ni suffixe de copie censurée). */
    fun titleOf(fileName: String): String =
        fileName.substringBeforeLast('.')
            .replace(Regex("""\s*-\s*censuré\s*$"""), "")
            .replace(Regex("""\s*\[[^\[\]]+]\s*(?:\(\d+\))?\s*$"""), "")
            .trim()

    /** Identifiant entre crochets du nom de fichier, casse conservée (nécessaire pour YouTube). */
    fun bracketId(fileName: String): String? =
        Regex("""\[([^\[\]]+)]\s*(?:\(\d+\))?\s*(?:-\s*censuré\s*)?\.[A-Za-z0-9]+$""").find(fileName)?.groupValues?.get(1)
}
