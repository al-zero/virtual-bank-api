package com.vbank.rail;

import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RailTransferRepository extends JpaRepository<RailTransfer, Long> {
    Optional<RailTransfer> findByPublicId(String publicId);
    Optional<RailTransfer> findByPublicIdAndUserId(String publicId, Long userId);
    Optional<RailTransfer> findByUserIdAndIdempotencyKey(Long userId, String idempotencyKey);
    Optional<RailTransfer> findByRailAndProviderReference(String rail, String providerReference);
    List<RailTransfer> findByUserIdOrderByIdDesc(Long userId, Pageable page);
    List<RailTransfer> findByPublicIdIn(java.util.Collection<String> publicIds);
    long countByRailAndStatus(String rail, RailTransferStatus status);
    long countByRailAndDirectionAndStatus(String rail, RailDirection direction, RailTransferStatus status);
    List<RailTransfer> findTop20ByDirectionAndStatusOrderByIdAsc(RailDirection direction, RailTransferStatus status);
    List<RailTransfer> findTop20ByStatusAndOnwardRailIsNotNullAndOnwardTransferIdIsNullAndOnwardNoteIsNullOrderByIdAsc(
            RailTransferStatus status);
    List<RailTransfer> findByUserIdAndOnwardRailIsNotNullOrderByIdDesc(Long userId, Pageable page);
    List<RailTransfer> findByUserIdAndDirectionOrderByIdDesc(Long userId, RailDirection direction, Pageable page);
}
