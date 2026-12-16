package cn.jia.chat.service;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Internal persistence only. The domain adapter authenticates the reader, checks visibility
 * and serializes append/acknowledge under its stream root lock in the same transaction. */
final class UserStreamState {
    record Reader(String tenant,String owner,String client) {}
    record Stream(Reader reader,String kind,String id,long generation) {}
    record TargetSet(Reader reader,String scope,String kind) {}
    record Pin(String id,boolean pinned,long revision) {}
    static class Conflict extends RuntimeException {}
    private final JdbcTemplate jdbc;
    UserStreamState(JdbcTemplate jdbc){this.jdbc=jdbc;}
    private void requireTransaction(){
        if(!TransactionSynchronizationManager.isActualTransactionActive())throw new IllegalStateException("Transaction required");
    }
    void append(Stream stream,String producerKind,String producerId,String eventKey,String itemId){
        requireTransaction();
        Reader r=stream.reader;
        var last=jdbc.query("""
            SELECT position_no FROM user_stream_receipt WHERE tenant_id=? AND owner_jiacn=? AND client_id=?
            AND stream_kind=? AND stream_id=? AND generation=? ORDER BY position_no DESC LIMIT 1 FOR UPDATE
            """,(rs,n)->rs.getLong(1),r.tenant,r.owner,r.client,stream.kind,stream.id,stream.generation);
        long next=last.isEmpty()?1:Math.incrementExact(last.getFirst());
        if(jdbc.update("""
            INSERT INTO user_stream_receipt(tenant_id,owner_jiacn,client_id,stream_kind,stream_id,generation,
                position_no,producer_kind,producer_id,event_key,item_id,committed_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
            """,r.tenant,r.owner,r.client,stream.kind,stream.id,stream.generation,next,producerKind,producerId,
                eventKey,itemId,System.currentTimeMillis())!=1)throw new IllegalStateException("Receipt insert failed");
    }
    void acknowledge(Stream stream,long through){
        requireTransaction();
        Reader r=stream.reader;
        // The adapter also verifies that the exact target is still visible before calling this method.
        var target=jdbc.query("""
            SELECT position_no FROM user_stream_receipt WHERE tenant_id=? AND owner_jiacn=? AND client_id=?
            AND stream_kind=? AND stream_id=? AND generation=? AND position_no=? FOR UPDATE
            """,(rs,n)->rs.getLong(1),r.tenant,r.owner,r.client,stream.kind,stream.id,stream.generation,through);
        if(target.isEmpty())throw new IllegalArgumentException("Unknown position");
        jdbc.update("""
            UPDATE user_stream_receipt SET seen=TRUE WHERE tenant_id=? AND owner_jiacn=? AND client_id=?
            AND stream_kind=? AND stream_id=? AND generation=? AND position_no<=? AND seen=FALSE
            """,r.tenant,r.owner,r.client,stream.kind,stream.id,stream.generation,through);
    }
    private static final String PIN_SET="tenant_id=? AND owner_jiacn=? AND client_id=? AND scope_kind=? AND subject_kind=?";
    List<Pin> pins(TargetSet set){
        Reader r=set.reader;
        return jdbc.query("SELECT subject_id,pinned,revision FROM user_subject_pin WHERE "+PIN_SET,
                (rs,n)->new Pin(rs.getString(1),rs.getBoolean(2),rs.getLong(3)),r.tenant,r.owner,r.client,set.scope,set.kind);
    }
    Pin pin(TargetSet set,String id,boolean pinned,long expected){
        requireTransaction();
        Reader r=set.reader;
        jdbc.update("""
            INSERT INTO user_subject_pin(tenant_id,owner_jiacn,client_id,scope_kind,subject_kind,subject_id,pinned,revision)
            VALUES(?,?,?,?,?,?,FALSE,0) ON DUPLICATE KEY UPDATE revision=revision
            """,r.tenant,r.owner,r.client,set.scope,set.kind,id);
        Pin prior=jdbc.queryForObject("SELECT pinned,revision FROM user_subject_pin WHERE "+PIN_SET+" AND subject_id=? FOR UPDATE",
                (rs,n)->new Pin(id,rs.getBoolean(1),rs.getLong(2)),r.tenant,r.owner,r.client,set.scope,set.kind,id);
        if(prior.pinned==pinned)return prior;
        if(prior.revision!=expected || jdbc.update("UPDATE user_subject_pin SET pinned=?,revision=revision+1 WHERE "+PIN_SET+
                " AND subject_id=? AND revision=?",pinned,r.tenant,r.owner,r.client,set.scope,set.kind,id,expected)!=1)throw new Conflict();
        return new Pin(id,pinned,Math.incrementExact(expected));
    }
}
