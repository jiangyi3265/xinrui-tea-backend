package com.ruoyi.web.tea;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

// One SQL transaction owns an ordered group. Only simple token additions can
// be combined. All other account changes use the regular per-operation path.
final class TeaLoginBatch {
    static final int MAX = 4;
    static final class IndividualTransactions extends RuntimeException {
        private static final long serialVersionUID = 1L;
        IndividualTransactions(){super(null,null,false,false);}
    }

    static final class Credentials {
        final Map<String,Object> params;
        final String token, proof;
        Credentials(Map<String,Object> params,String token,String proof) {
            this.params=params;
            this.token=token;
            this.proof=proof;
        }
    }

    private final List<String> paths = new ArrayList<>(), values = new ArrayList<>(), actors = new ArrayList<>();
    private long initialRevision;
    private String finalStamp;

    void append(ObjectMapper json,long revision,String stamp,Map<?,?> session,String token,String actor) throws Exception {
        String path="$.sessions."+json.writeValueAsString(token);
        if (paths.isEmpty()) initialRevision=revision;
        if (revision!=initialRevision+paths.size() || paths.size()>=MAX || paths.contains(path))
            throw new IllegalStateException("Invalid session batch");
        paths.add(path);
        values.add(json.writeValueAsString(session));
        actors.add(actor);
        finalStamp=stamp;
    }

    void flush(JdbcTemplate jdbc) {
        int size=paths.size();
        if (size==0) return;
        String pairs=String.join("",Collections.nCopies(size,",?,CAST(? AS JSON)"));
        String checks=String.join("",Collections.nCopies(size,",?"));
        List<Object> args=new ArrayList<>();
        for (int i=0;i<size;i++) { args.add(paths.get(i)); args.add(values.get(i)); }
        args.add(size);
        args.add(finalStamp);
        args.add(initialRevision);
        args.addAll(paths);
        String sql="UPDATE tea_business_state SET state_json=JSON_INSERT(state_json"+pairs+"),"
                +"revision=revision+?,engine_snapshot=?,updated_at=CURRENT_TIMESTAMP"
                +" WHERE id=1 AND revision=? AND JSON_CONTAINS_PATH(state_json,'one'"+checks+")=0";
        if (jdbc.update(sql,args.toArray())!=1) throw new IllegalStateException("Session batch revision or token conflict");
        args.clear();
        for (int i=0;i<size;i++) { args.add(initialRevision+i+1); args.add(actors.get(i)); }
        String rows=String.join(",",Collections.nCopies(size,"(?,?,'/member/accountLogin','POST')"));
        if (jdbc.update("INSERT INTO tea_business_audit(revision, actor, route, method) VALUES "+rows,args.toArray())!=size)
            throw new IllegalStateException("Incomplete session audit");
        paths.clear();
        values.clear();
        actors.clear();
    }
}
