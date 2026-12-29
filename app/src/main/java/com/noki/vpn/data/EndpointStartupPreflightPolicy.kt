package com.noki.vpn.data

object EndpointStartupPreflightPolicy {
    private const val MIN_DEFAULT_MAX_ATTEMPTS = 8

    data class Result(
        val selected: BackendEndpointCandidate?,
        val failedTcpCodes: List<String>,
        val hasReachablePrecheck: Boolean,
    ) {
        val shouldPenalizeFailedTcp: Boolean
            get() = hasReachablePrecheck && failedTcpCodes.isNotEmpty()
    }

    fun selectWithTcpPrecheck(
        candidates: List<BackendEndpointCandidate>,
        health: Map<String, EndpointHealth>,
        networkKind: EndpointRankingPolicy.NetworkKind,
        nowMillis: Long,
        rotationIndex: (String) -> Int,
        canReach: (BackendEndpointCandidate) -> Boolean?,
        maxAttempts: Int? = null,
    ): Result {
        val failedCodes = mutableListOf<String>()
        var untested: BackendEndpointCandidate? = null
        val excludedCodes = mutableSetOf<String>()
        val rotationBases = mutableMapOf<String, Int>()
        val stableRotationIndex = { rotationKey: String ->
            rotationBases.getOrPut(rotationKey) { rotationIndex(rotationKey) }
        }
        val effectiveMaxAttempts = (maxAttempts ?: defaultMaxAttempts(candidates)).coerceAtLeast(0)
        var attempts = 0
        while (attempts < effectiveMaxAttempts) {
            if (Thread.currentThread().isInterrupted) throw kotlinx.coroutines.CancellationException("preflight cancelled")
            val selection = EndpointRankingPolicy.select(
                candidates = candidates,
                health = health,
                networkKind = networkKind,
                nowMillis = nowMillis,
                rotationIndex = stableRotationIndex,
                excludedCodes = excludedCodes,
            ) ?: break
            attempts += 1
            if (!EndpointTransportPolicy.requiresTcpPrecheck(selection.candidate)) {
                return Result(
                    selected = selection.candidate,
                    failedTcpCodes = failedCodes,
                    hasReachablePrecheck = false,
                )
            }
            when (canReach(selection.candidate)) {
                true -> return Result(
                    selected = selection.candidate,
                    failedTcpCodes = failedCodes,
                    hasReachablePrecheck = true,
                )
                false -> failedCodes += selection.candidate.code
                null -> if (untested == null) untested = selection.candidate
            }
            excludedCodes += selection.candidate.code
        }

        return Result(
            selected = untested,
            failedTcpCodes = failedCodes,
            hasReachablePrecheck = false,
        )
    }

    private fun defaultMaxAttempts(candidates: List<BackendEndpointCandidate>): Int {
        val usableCandidateCount = candidates.count { candidate ->
            !candidate.canaryOnly && EndpointSecurityPolicy.isAllowedCandidate(candidate)
        }
        return maxOf(MIN_DEFAULT_MAX_ATTEMPTS, usableCandidateCount)
    }
}
