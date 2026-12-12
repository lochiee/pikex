package pikex.library

fun normalizeLoginAccount(input: String, countryCode: String? = null): String {
    fun clean(value: String) = buildString {
        for (character in value) when {
            character.category == CharCategory.FORMAT -> Unit
            character in '０'..'９' -> append('0' + (character.code - '０'.code))
            character == '＋' -> append('+')
            character == '（' -> append('(')
            character == '）' -> append(')')
            else -> append(character)
        }
    }.trim()
    val account = clean(input)
    if (account.isEmpty()) throw CatalogFailure("请输入邮箱或手机号")
    if (countryCode != null || account.startsWith('+') || account.startsWith("00")) {
        val compact = account.filterNot { it.isWhitespace() || it in "()-" }
        val number = when {
            compact.startsWith('+') -> compact
            compact.startsWith("00") -> "+" + compact.drop(2)
            else -> {
                val code = clean(countryCode.orEmpty()).removePrefix("+")
                if (!Regex("[1-9][0-9]{0,2}").matches(code)) throw CatalogFailure("请输入有效的国家或地区区号")
                val local = if (code in setOf("81", "82", "44", "61", "64", "886", "49", "33")) compact.removePrefix("0") else compact
                "+$code$local"
            }
        }
        if (!Regex("\\+[1-9][0-9]{6,14}").matches(number)) throw CatalogFailure("请输入有效的手机号，国际号码需包含国家或地区区号")
        return number
    }
    if (account.length > 254 || account.any { it.isWhitespace() || it.isISOControl() }) throw CatalogFailure("请检查邮箱或用户名格式")
    return account
}
