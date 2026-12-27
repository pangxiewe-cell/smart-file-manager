package me.insitu.files.core.domain.contract

/**
 * 核心跨模块接口统一出口（与各领域子包中的契约为同一类型）。
 */
typealias AiGateway = me.insitu.files.core.domain.ai.AiGateway
typealias SafeFileExecutor = me.insitu.files.core.domain.exec.SafeFileExecutor
typealias IndexRepository = me.insitu.files.core.domain.repo.IndexRepository
typealias OcrEngine = me.insitu.files.core.domain.parser.OcrEngine
typealias StorageChannelAdapter = me.insitu.files.core.domain.storage.StorageChannelAdapter
typealias OnDemandRelocator = me.insitu.files.core.domain.storage.OnDemandRelocator
typealias StabilityGate = me.insitu.files.core.domain.storage.StabilityGate
