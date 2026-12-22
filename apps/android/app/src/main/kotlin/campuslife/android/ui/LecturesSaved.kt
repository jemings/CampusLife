package campuslife.android.ui

import android.os.Bundle
import campuslife.android.lectures.OpenLecture

internal fun OpenLecture.toBundle(): Bundle = Bundle()

internal fun lectureOf(saved: Bundle): OpenLecture? = null
