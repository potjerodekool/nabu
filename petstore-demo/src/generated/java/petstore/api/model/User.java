package petstore.api.model;

@javax.annotation.processing.Generated(date = "2026-11-02T16:43:32.1410547", value = "io.github.potjerodekool.openapi.common.generate.model.ModelsGenerator")
public class User{

    public User() {
    }

    public User(
        long id,java.lang.String username,java.lang.String firstName,java.lang.String lastName,java.lang.String email,java.lang.String password,java.lang.String phone,int userStatus) {
        this.id = id; 
        this.username = username; 
        this.firstName = firstName; 
        this.lastName = lastName; 
        this.email = email; 
        this.password = password; 
        this.phone = phone; 
        this.userStatus = userStatus; 
    }

    @com.fasterxml.jackson.annotation.JsonProperty(value = "id")

    private long id;
    @com.fasterxml.jackson.annotation.JsonProperty(value = "username")

    private java.lang.String username;
    @com.fasterxml.jackson.annotation.JsonProperty(value = "firstName")

    private java.lang.String firstName;
    @com.fasterxml.jackson.annotation.JsonProperty(value = "lastName")

    private java.lang.String lastName;
    @com.fasterxml.jackson.annotation.JsonProperty(value = "email")

    private java.lang.String email;
    @com.fasterxml.jackson.annotation.JsonProperty(value = "password")

    private java.lang.String password;
    @com.fasterxml.jackson.annotation.JsonProperty(value = "phone")

    private java.lang.String phone;
    @com.fasterxml.jackson.annotation.JsonProperty(value = "userStatus")

    private int userStatus;
    public long getId() {
        return this.id;
    }
    public java.lang.String getUsername() {
        return this.username;
    }
    public java.lang.String getFirstName() {
        return this.firstName;
    }
    public java.lang.String getLastName() {
        return this.lastName;
    }
    public java.lang.String getEmail() {
        return this.email;
    }
    public java.lang.String getPassword() {
        return this.password;
    }
    public java.lang.String getPhone() {
        return this.phone;
    }
    public int getUserStatus() {
        return this.userStatus;
    }
    public void setId(final long id) {
        this.id = id;
    }
    public void setUsername(final java.lang.String username) {
        this.username = username;
    }
    public void setFirstName(final java.lang.String firstName) {
        this.firstName = firstName;
    }
    public void setLastName(final java.lang.String lastName) {
        this.lastName = lastName;
    }
    public void setEmail(final java.lang.String email) {
        this.email = email;
    }
    public void setPassword(final java.lang.String password) {
        this.password = password;
    }
    public void setPhone(final java.lang.String phone) {
        this.phone = phone;
    }
    public void setUserStatus(final int userStatus) {
        this.userStatus = userStatus;
    }
    public
     User id(final long id) {
        this.id = id;
        return  this;
    }
    public
     User username(final java.lang.String username) {
        this.username = username;
        return  this;
    }
    public
     User firstName(final java.lang.String firstName) {
        this.firstName = firstName;
        return  this;
    }
    public
     User lastName(final java.lang.String lastName) {
        this.lastName = lastName;
        return  this;
    }
    public
     User email(final java.lang.String email) {
        this.email = email;
        return  this;
    }
    public
     User password(final java.lang.String password) {
        this.password = password;
        return  this;
    }
    public
     User phone(final java.lang.String phone) {
        this.phone = phone;
        return  this;
    }
    public
     User userStatus(final int userStatus) {
        this.userStatus = userStatus;
        return  this;
    }
}