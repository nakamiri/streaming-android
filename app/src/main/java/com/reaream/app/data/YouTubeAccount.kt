package com.reaream.app.data

/** The one YouTube account every account-linked stream uses. [channelName] is blank until it has been fetched. */
data class YouTubeAccount(val channelName: String)

/** Channel text for an account-linked stream; [account] is null while signed out. */
fun youtubeChannelLabel(account: YouTubeAccount?): String = when {
    account == null -> "アカウント未連携"
    account.channelName.isBlank() -> "YouTube"
    else -> account.channelName
}
