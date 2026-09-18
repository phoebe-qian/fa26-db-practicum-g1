import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.Statement;

public class Main {

    public static void main(String[] args) throws Exception {

        String sql = "SELECT name, age FROM students WHERE age > 20";

        Statement statement = CCJSqlParserUtil.parse(sql);

        System.out.println(statement);
        System.out.println(statement.getClass());
    }
}