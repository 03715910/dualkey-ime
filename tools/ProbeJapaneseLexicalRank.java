import io.github.dualkey.core.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPInputStream;

/** Offline comparison for the checked-in synthetic corpus, never user input or learning data. */
public class ProbeJapaneseLexicalRank {
    public static void main(String[] args) throws Exception {
        Path root=Path.of(".").toAbsolutePath(), cache=root.resolve(".local/lexical-probe");
        Files.createDirectories(cache);
        JapaneseLexicon[] lex=new JapaneseLexicon[2]; int i=0;
        for(String dict:List.of("japanese","semantic")){
            Path dest=cache.resolve(dict+".dkl"), compressed=root.resolve("app/src/main/assets/"+dict+"/lexicon.dklz");
            // No stale cache: every run uses the two dictionaries of the checked-out project.
            try(var in=new GZIPInputStream(Files.newInputStream(compressed),65536)){
                Files.copy(in,dest,StandardCopyOption.REPLACE_EXISTING);
            }
            lex[i++]=JapaneseLexicon.Companion.open(dest.toFile());
        }
        var engine=new DictionaryConversionEngine(lex[0],Map::of);
        int n=0,first=0,three=0,found=0;
        for(String row:Files.readAllLines((args.length==0?root.resolve("tools/conversion_v2_cases.tsv"):Path.of(args[0])))){
            if(row.isBlank()||row.startsWith("#")) continue;
            var c=row.split("\\t",-1); if(c.length!=6) throw new IllegalArgumentException("Unexpected fixture");
            Candidate ctx=c[4].isEmpty()?null:new Candidate(c[4],c[3],CandidateKind.WORD,null,List.of(),null);
            var values=JapaneseCandidates.INSTANCE.generate(c[2],c[1].equals("predict"),64,engine,
                List.of(),List.of(),lex[1],Map.of(),new ExpressionCandidates(),false,false,ctx,1_700_000_000_000L,true,0).getAll();
            Set<String> accept=new HashSet<>(Arrays.asList(c[5].split(java.util.regex.Pattern.quote("|"))));
            ++n; int rank=0;
            for(var v:values){++rank;if(v.getLeading()==null&&accept.contains(v.getText()))break;}
            if(values.stream().noneMatch(v->v.getLeading()==null&&accept.contains(v.getText())))rank=0;
            if(rank==1)first++;if(rank>0&&rank<=3)three++;if(rank>0)found++;
            System.out.println(n+" "+rank); // numbered fixture only
        }
        System.out.printf("TOTAL=%d TOP1=%d TOP3=%d FOUND64=%d%n",n,first,three,found);
    }
}
