package chat.ratatosk.desktop.ui.theme

import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CardElevation
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.FloatingActionButtonElevation
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import chat.ratatosk.desktop.util.Lite

/*
 * Тени компонентов в одном месте: в облегчённом режиме ([Lite]) их нет,
 * иначе — значения Material 3 по умолчанию.
 */

@Composable
fun cardElevation(): CardElevation =
    if (Lite.enabled) CardDefaults.cardElevation(defaultElevation = 0.dp) else CardDefaults.cardElevation()

@Composable
fun fabElevation(): FloatingActionButtonElevation =
    if (Lite.enabled) FloatingActionButtonDefaults.elevation(0.dp, 0.dp, 0.dp, 0.dp)
    else FloatingActionButtonDefaults.elevation()

/** Тень вложенного блока в пузыре сообщения (цитата, вложение). */
val bubbleShadow: Dp
    get() = if (Lite.enabled) 0.dp else 2.dp
