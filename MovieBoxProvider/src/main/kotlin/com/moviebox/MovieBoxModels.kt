package com.moviebox

import com.fasterxml.jackson.annotation.JsonProperty

data class XUserHeader(
    @JsonProperty("token") val token: String? = null,
    @JsonProperty("userId") val userId: String? = null,
)

data class ApiEnvelope<T>(
    @JsonProperty("code") val code: Int? = null,
    @JsonProperty("message") val message: String? = null,
    @JsonProperty("data") val data: T? = null,
)

data class HomeData(
    @JsonProperty("operatingList") val operatingList: List<OperatingItem>? = emptyList(),
)

data class OperatingItem(
    @JsonProperty("type") val type: String? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("subjects") val subjects: List<SubjectItem>? = emptyList(),
    @JsonProperty("mixTabs") val mixTabs: List<MixTabItem>? = emptyList(),
)

data class MixTabItem(
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("subjects") val subjects: List<SubjectItem>? = emptyList(),
)

data class TrendingData(
    @JsonProperty("subjectList") val subjectList: List<SubjectItem>? = emptyList(),
    @JsonProperty("pager") val pager: PagerInfo? = null,
)

data class RecentlyUpdatedData(
    @JsonProperty("subjects") val subjects: List<SubjectItem>? = emptyList(),
    @JsonProperty("pager") val pager: PagerInfo? = null,
)

data class SearchData(
    @JsonProperty("items") val items: List<SubjectItem>? = emptyList(),
    @JsonProperty("pager") val pager: PagerInfo? = null,
)

data class PagerInfo(
    @JsonProperty("hasMore") val hasMore: Boolean? = false,
)

data class CoverInfo(
    @JsonProperty("url") val url: String? = null,
)

data class VideoAddress(
    @JsonProperty("url") val url: String? = null,
)

data class TrailerInfo(
    @JsonProperty("videoAddress") val videoAddress: VideoAddress? = null,
    @JsonProperty("cover") val cover: CoverInfo? = null,
)

data class SubjectItem(
    @JsonProperty("subjectId") val subjectId: String? = null,
    @JsonProperty("subjectType") val subjectType: Int? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("description") val description: String? = null,
    @JsonProperty("releaseDate") val releaseDate: String? = null,
    @JsonProperty("duration") val duration: Int? = null,
    @JsonProperty("genre") val genre: String? = null,
    @JsonProperty("cover") val cover: CoverInfo? = null,
    @JsonProperty("countryName") val countryName: String? = null,
    @JsonProperty("imdbRatingValue") val imdbRatingValue: String? = null,
    @JsonProperty("detailPath") val detailPath: String? = null,
    @JsonProperty("hasResource") val hasResource: Boolean? = true,
    @JsonProperty("trailer") val trailer: TrailerInfo? = null,
    @JsonProperty("isPornographic") val isPornographic: Boolean? = false,
)

data class StarItem(
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("character") val character: String? = null,
    @JsonProperty("avatarUrl") val avatarUrl: String? = null,
)

data class SeasonItem(
    @JsonProperty("se") val se: Int? = 0,
    @JsonProperty("maxEp") val maxEp: Int? = 0,
    @JsonProperty("allEp") val allEp: String? = null,
)

data class ResourceInfo(
    @JsonProperty("seasons") val seasons: List<SeasonItem>? = emptyList(),
)

data class DetailData(
    @JsonProperty("subject") val subject: SubjectItem? = null,
    @JsonProperty("stars") val stars: List<StarItem>? = emptyList(),
    @JsonProperty("resource") val resource: ResourceInfo? = null,
    @JsonProperty("isForbid") val isForbid: Boolean? = false,
)

data class PlayData(
    @JsonProperty("streams") val streams: List<StreamItem>? = emptyList(),
    @JsonProperty("dash") val dash: List<StreamItem>? = emptyList(),
    @JsonProperty("hls") val hls: List<StreamItem>? = emptyList(),
    @JsonProperty("vipLocked") val vipLocked: Boolean? = false,
    @JsonProperty("limited") val limited: Boolean? = false,
)

data class StreamItem(
    @JsonProperty("format") val format: String? = null,
    @JsonProperty("id") val id: String? = null,
    @JsonProperty("url") val url: String? = null,
    @JsonProperty("resolutions") val resolutions: String? = null,
    @JsonProperty("size") val size: String? = null,
    @JsonProperty("duration") val duration: Int? = null,
    @JsonProperty("codecName") val codecName: String? = null,
    @JsonProperty("signCookie") val signCookie: String? = null,
    @JsonProperty("signHeaderKey") val signHeaderKey: String? = null,
    @JsonProperty("vipLocked") val vipLocked: Boolean? = false,
)

data class CaptionData(
    @JsonProperty("captions") val captions: List<CaptionItem>? = emptyList(),
)

data class CaptionItem(
    @JsonProperty("lan") val lan: String? = null,
    @JsonProperty("lanName") val lanName: String? = null,
    @JsonProperty("url") val url: String? = null,
)

data class LoadLinkPayload(
    @JsonProperty("subjectId") val subjectId: String,
    @JsonProperty("detailPath") val detailPath: String,
    @JsonProperty("se") val se: Int = 0,
    @JsonProperty("ep") val ep: Int = 0,
)
