/*
 * Adapted from Ionic (https://github.com/skies-starred/Ionic)
 * Copyright (c) 2025, Starred
 * All rights reserved.
 *
 * Use of this source code is governed by the BSD 3-Clause License;
 * see THIRD_PARTY_LICENSES.md. Modified for PathWalker.
 */

package com.brian.pathwalker.api.storage

import com.brian.pathwalker.PathWalker
import foo.starred.kontext.api.storage.impl.generic.impl.GenericJsonStore

class JsonStore(path: String, tts: Int = 15) : GenericJsonStore(PathWalker.Data.id, path, tts)
