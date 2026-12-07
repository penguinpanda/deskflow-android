package org.tfv.deskflow.services

import org.tfv.deskflow.client.events.KeyboardEvent
import org.tfv.deskflow.client.models.keys.KeyModifierMask

/**
 * X11 keysym -> USB HID usage id / modifier byte（US 布局）。
 * Deskflow 发的是 keysym，而 HID 需要 usage id，两套编号完全不同。
 */
object UhidKeyMap {

  private val shiftedSpecials =
    mapOf(
      '!' to 0x1E, '@' to 0x1F, '#' to 0x20, '$' to 0x21, '%' to 0x22, '^' to 0x23,
      '&' to 0x24, '*' to 0x25, '(' to 0x26, ')' to 0x27,
      '_' to 0x2D, '+' to 0x2E, '{' to 0x2F, '}' to 0x30, '|' to 0x31,
      ':' to 0x33, '"' to 0x34, '~' to 0x35, '<' to 0x36, '>' to 0x37, '?' to 0x38,
    )

  /** keysym -> HID usage，null 表示这是修饰键或未知键。 */
  fun usageFor(rawKeysym: Int): Int? {
    // Deskflow 客户端把特殊键发成 0xEFxx（不是 X11 的 0xFFxx），先归一化再查表，
    // 否则回车、退格、Esc、方向键这类键会被直接丢掉。
    val keysym = if (rawKeysym in 0xEF00..0xEFFF) rawKeysym + 0x1000 else rawKeysym

    // 可打印 ASCII
    if (keysym in 0x61..0x7A) return 0x04 + (keysym - 0x61) // a-z
    if (keysym in 0x41..0x5A) return 0x04 + (keysym - 0x41) // A-Z
    if (keysym in 0x31..0x39) return 0x1E + (keysym - 0x31) // 1-9
    if (keysym == 0x30) return 0x27 // 0
    when (keysym) {
      0x20 -> return 0x2C // space
      0x2D -> return 0x2D // -
      0x3D -> return 0x2E // =
      0x5B -> return 0x2F // [
      0x5D -> return 0x30 // ]
      0x5C -> return 0x31 // backslash
      0x3B -> return 0x33 // ;
      0x27 -> return 0x34 // '
      0x60 -> return 0x35 // grave
      0x2C -> return 0x36 // ,
      0x2E -> return 0x37 // .
      0x2F -> return 0x38 // /
    }
    shiftedSpecials[keysym.toChar()]?.let { return it }

    // 特殊键（X11 keysym 0xFFxx）；同时兼容以 ASCII 控制码形式发来的情况
    return when (keysym) {
      0x08 -> 0x2A // BackSpace（ASCII BS）
      0x09 -> 0x2B // Tab（ASCII HT）
      0x0D -> 0x28 // Return（ASCII CR）
      0x1B -> 0x29 // Escape（ASCII ESC）
      0x7F -> 0x4C // Delete（ASCII DEL）
      0xFF0D, 0xFF8D -> 0x28 // Return / KP_Enter
      0xFF1B -> 0x29 // Escape
      0xFF08 -> 0x2A // BackSpace
      0xFF09 -> 0x2B // Tab
      0xFFFF, 0xFF9F -> 0x4C // Delete
      0xFF50 -> 0x4A // Home
      0xFF57 -> 0x4D // End
      0xFF55 -> 0x4B // PageUp
      0xFF56 -> 0x4E // PageDown
      0xFF51 -> 0x50 // Left
      0xFF52 -> 0x52 // Up
      0xFF53 -> 0x4F // Right
      0xFF54 -> 0x51 // Down
      0xFF63 -> 0x49 // Insert
      0xFF67 -> 0x65 // Menu
      in 0xFFBE..0xFFC9 -> 0x3A + (keysym - 0xFFBE) // F1-F12
      else -> null
    }
  }

  /** 事件里的修饰键状态 -> HID 修饰字节。 */
  fun modifiersFor(mask: KeyModifierMask): Int {
    var value = 0
    if (mask.isControl) value = value or 0x01
    if (mask.isShift) value = value or 0x02
    if (mask.isAlt) value = value or 0x04
    if (mask.isMeta || mask.isSuper) value = value or 0x08
    return value
  }

  fun modifiersOf(event: KeyboardEvent): Int = modifiersFor(event.getModifiers())
}
