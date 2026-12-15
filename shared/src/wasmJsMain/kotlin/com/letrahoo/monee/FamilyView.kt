package com.letrahoo.monee

import kotlin.js.js

internal actual fun preferFamilyView(): Boolean = js("new URLSearchParams(window.location.search).get('view') === 'family'")
