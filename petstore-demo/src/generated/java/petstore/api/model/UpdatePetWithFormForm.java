package petstore.api.model;

@javax.annotation.processing.Generated(date = "2026-11-02T16:43:32.0407474", value = "io.github.potjerodekool.openapi.common.generate.model.ModelsGenerator")
public class UpdatePetWithFormForm{

    public UpdatePetWithFormForm() {
    }

    public UpdatePetWithFormForm(
        java.lang.String name,java.lang.String status) {
        this.name = name; 
        this.status = status; 
    }

    @com.fasterxml.jackson.annotation.JsonProperty(value = "name")

    private java.lang.String name;
    @com.fasterxml.jackson.annotation.JsonProperty(value = "status")

    private java.lang.String status;
    public java.lang.String getName() {
        return this.name;
    }
    public java.lang.String getStatus() {
        return this.status;
    }
    public void setName(final java.lang.String name) {
        this.name = name;
    }
    public void setStatus(final java.lang.String status) {
        this.status = status;
    }
    public
     UpdatePetWithFormForm name(final java.lang.String name) {
        this.name = name;
        return  this;
    }
    public
     UpdatePetWithFormForm status(final java.lang.String status) {
        this.status = status;
        return  this;
    }
}