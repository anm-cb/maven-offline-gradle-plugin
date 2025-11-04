package io.github.yubyf.mavenoffline

sealed class Credentials {
    object None : Credentials()
    data class Basic(val username: String? = null, val password: String? = null) : Credentials()
    data class Header(val name: String? = null, val value: String? = null) : Credentials()
}
