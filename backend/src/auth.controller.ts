import {
  Body,
  Controller,
  HttpCode,
  HttpStatus,
  Post,
  Req,
  UseGuards,
} from "@nestjs/common";
import { Request } from "express";
import { AuthGuard, AuthService } from "./auth.service";
import {
  ChangePasswordDto,
  EmailVerificationConfirmDto,
  EmailVerificationResendDto,
  LoginDto,
  PasswordResetConfirmDto,
  PasswordResetRequestDto,
  RefreshDto,
  RegisterDto,
} from "./auth.dto";
import { badRequest, requestActor } from "./common";

@Controller("v1/auth")
export class AuthController {
  constructor(private readonly auth: AuthService) {}

  @Post("register")
  @HttpCode(HttpStatus.CREATED)
  register(@Body() request: RegisterDto): Promise<Record<string, unknown>> {
    return this.auth.register(request);
  }

  @Post("login")
  @HttpCode(HttpStatus.OK)
  login(@Body() request: LoginDto): Promise<Record<string, unknown>> {
    return this.auth.login(request);
  }

  @Post("email-verification/confirm")
  @HttpCode(HttpStatus.NO_CONTENT)
  confirm(@Body() request: EmailVerificationConfirmDto): Promise<void> {
    return this.auth.confirmEmailVerification(request);
  }

  @Post("email-verification/resend")
  @HttpCode(HttpStatus.NO_CONTENT)
  resend(@Body() request: EmailVerificationResendDto): Promise<void> {
    return this.auth.resendEmailVerification(request);
  }

  @Post("refresh")
  @HttpCode(HttpStatus.OK)
  refresh(@Body() request: RefreshDto): Promise<Record<string, unknown>> {
    return this.auth.refresh(request);
  }

  @Post("logout")
  @UseGuards(AuthGuard)
  @HttpCode(HttpStatus.NO_CONTENT)
  logout(@Req() request: Request): Promise<void> {
    return this.auth.logout(requestActor(request));
  }

  @Post("password/change")
  @UseGuards(AuthGuard)
  @HttpCode(HttpStatus.OK)
  changePassword(@Req() request: Request, @Body() body: ChangePasswordDto): Promise<Record<string, unknown>> {
    return this.auth.changePassword(requestActor(request), body);
  }

  @Post("password/reset/request")
  @HttpCode(HttpStatus.OK)
  async requestPasswordReset(@Body() request: PasswordResetRequestDto): Promise<Record<string, string>> {
    await this.auth.requestPasswordReset(request);
    return { message: "If the account exists, a reset message has been sent." };
  }

  @Post("password/reset/confirm")
  @HttpCode(HttpStatus.OK)
  async confirmPasswordReset(@Body() request: PasswordResetConfirmDto): Promise<Record<string, string>> {
    if (!(await this.auth.confirmPasswordReset(request))) {
      throw badRequest("RESET_CODE_INVALID", "Mã khôi phục không đúng hoặc đã hết hạn.");
    }
    return { message: "Password changed. Please sign in again." };
  }
}
