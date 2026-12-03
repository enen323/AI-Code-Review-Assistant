package a;

public class Service {

    private final Helper helper = new Helper();

    public String run() {
        return helper.help();
    }
}
