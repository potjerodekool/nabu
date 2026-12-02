package petstore.api.model;

@javax.annotation.processing.Generated(date = "2026-11-02T16:43:32.1002987", value = "io.github.potjerodekool.openapi.common.generate.model.ModelsGenerator")
public class Category{

    public Category() {
    }

    public Category(
        long id,java.lang.String name) {
        this.id = id; 
        this.name = name; 
    }

    @com.fasterxml.jackson.annotation.JsonProperty(value = "id")

    private long id;
    @com.fasterxml.jackson.annotation.JsonProperty(value = "name")

    private java.lang.String name;
    public long getId() {
        return this.id;
    }
    public java.lang.String getName() {
        return this.name;
    }
    public void setId(final long id) {
        this.id = id;
    }
    public void setName(final java.lang.String name) {
        this.name = name;
    }
    public
     Category id(final long id) {
        this.id = id;
        return  this;
    }
    public
     Category name(final java.lang.String name) {
        this.name = name;
        return  this;
    }
}