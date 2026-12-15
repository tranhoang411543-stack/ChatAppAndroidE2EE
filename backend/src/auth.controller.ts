import {
  Body,
  Controller,
  Delete,
  Get,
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
  AccountEcdhKeyDto,
  DeviceSwitchAccountKeyProofDto,
  DeviceSwitchReauthDto,
  DeviceSwitchQrChallengeDto,
  DeviceSwitchQrVerifyDto,
  DeviceSwitchQrRegisterDto,
  DeviceSwitchQrClaimDto,
  DeviceSwitchQrEnvelopeDto,
  EmailVerificationConfirmDto,
  EmailVerificationResendDto,
  LoginDto,
  PasswordResetConfirmDto,
  PasswordResetRequestDto,
  PasswordResetVerifyDto,
  PasswordChangeChallengeDto,
  PasswordChangeVerifyDto,
  DeviceSwitchCompleteDto,
  RefreshDto,
  RegisterDto,
  RegistrationStartDto,
  RegistrationOtpDto,
  RegistrationResendDto,
  RegistrationDeviceDto,
  TotpCodeDto,
  TotpDisableDto,
  TotpLoginVerifyDto,
  TotpSetupDto,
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

  @Post("registration/start")
  @HttpCode(HttpStatus.CREATED)
  startRegistration(@Body() request: RegistrationStartDto): Promise<Record<string, unknown>> {
    return this.auth.startRegistration(request);
  }

  @Post("registration/confirm")
  @HttpCode(HttpStatus.OK)
  confirmRegistration(@Body() request: RegistrationOtpDto): Promise<Record<string, unknown>> {
    return this.auth.confirmRegistration(request);
  }

  @Post("registration/resend")
  @HttpCode(HttpStatus.NO_CONTENT)
  resendRegistration(@Body() request: RegistrationResendDto): Promise<void> {
    return this.auth.resendRegistration(request);
  }

  @Post("registration/device")
  @HttpCode(HttpStatus.NO_CONTENT)
  completeRegistrationDevice(@Body() request: RegistrationDeviceDto): Promise<void> {
    return this.auth.completeRegistrationDevice(request);
  }

  @Post("login")
  @HttpCode(HttpStatus.OK)
  login(@Body() request: LoginDto): Promise<Record<string, unknown>> {
    return this.auth.login(request);
  }

  @Post("login/totp")
  @HttpCode(HttpStatus.OK)
  verifyLoginTotp(@Body() request: TotpLoginVerifyDto): Promise<Record<string, unknown>> {
    return this.auth.verifyLoginTotp(request);
  }

  @Get("device-switch/status")
  @UseGuards(AuthGuard)
  deviceSwitchStatus(@Req() request: Request): Promise<Record<string, unknown>> {
    return this.auth.deviceSwitchStatus(requestActor(request));
  }

  @Get("account-ecdh-key")
  @UseGuards(AuthGuard)
  accountEcdhKeyStatus(@Req() request: Request): Promise<{ registered: boolean }> {
    return this.auth.accountEcdhKeyStatus(requestActor(request));
  }

  @Post("account-ecdh-key")
  @UseGuards(AuthGuard)
  @HttpCode(HttpStatus.OK)
  registerAccountEcdhKey(
    @Req() request: Request,
    @Body() body: AccountEcdhKeyDto,
  ): Promise<Record<string, unknown>> {
    return this.auth.registerAccountEcdhKey(requestActor(request), body);
  }

  @Post("device-switch/reauth")
  @UseGuards(AuthGuard)
  @HttpCode(HttpStatus.OK)
  reauthenticateDeviceSwitch(
    @Req() request: Request,
    @Body() body: DeviceSwitchReauthDto,
  ): Promise<Record<string, unknown>> {
    return this.auth.reauthenticateDeviceSwitch(requestActor(request), body);
  }

  @Post("device-switch/qr/start")
  @UseGuards(AuthGuard)
  @HttpCode(HttpStatus.OK)
  startDeviceSwitchQr(@Req() request: Request): Promise<Record<string, unknown>> {
    return this.auth.startDeviceSwitchQr(requestActor(request));
  }

  @Post("device-switch/qr/verify")
  @UseGuards(AuthGuard)
  @HttpCode(HttpStatus.NO_CONTENT)
  verifyDeviceSwitchQr(@Req() request: Request, @Body() body: DeviceSwitchQrVerifyDto): Promise<void> {
    return this.auth.verifyDeviceSwitchQr(requestActor(request), body);
  }

  @Post("device-switch/qr/register")
  @UseGuards(AuthGuard)
  @HttpCode(HttpStatus.OK)
  registerDeviceSwitchQr(@Req() request: Request, @Body() body: DeviceSwitchQrRegisterDto): Promise<Record<string, unknown>> {
    return this.auth.registerDeviceSwitchQr(requestActor(request), body);
  }

  @Post("device-switch/qr/status")
  @UseGuards(AuthGuard)
  @HttpCode(HttpStatus.OK)
  sourceDeviceSwitchQrStatus(@Req() request: Request, @Body() body: DeviceSwitchQrChallengeDto): Promise<Record<string, unknown>> {
    return this.auth.sourceDeviceSwitchQrStatus(requestActor(request), body.challengeId);
  }

  @Post("device-switch/qr/envelope")
  @UseGuards(AuthGuard)
  @HttpCode(HttpStatus.NO_CONTENT)
  submitDeviceSwitchQrEnvelope(@Req() request: Request, @Body() body: DeviceSwitchQrEnvelopeDto): Promise<void> {
    return this.auth.submitDeviceSwitchQrEnvelope(requestActor(request), body);
  }

  @Post("device-switch/qr/claim")
  @UseGuards(AuthGuard)
  @HttpCode(HttpStatus.NO_CONTENT)
  claimDeviceSwitchQr(@Req() request: Request, @Body() body: DeviceSwitchQrClaimDto): Promise<void> {
    return this.auth.claimDeviceSwitchQr(requestActor(request), body.token);
  }

  @Get("device-switch/qr/envelope")
  @UseGuards(AuthGuard)
  receiveDeviceSwitchQrEnvelope(@Req() request: Request): Promise<Record<string, unknown>> {
    return this.auth.receiveDeviceSwitchQrEnvelope(requestActor(request));
  }

  @Post("device-switch/qr/cancel")
  @UseGuards(AuthGuard)
  @HttpCode(HttpStatus.NO_CONTENT)
  cancelDeviceSwitchQr(@Req() request: Request, @Body() body: DeviceSwitchQrChallengeDto): Promise<void> {
    return this.auth.cancelDeviceSwitchQr(requestActor(request), body.challengeId);
  }

  @Post("device-switch/account-key-proof")
  @UseGuards(AuthGuard)
  @HttpCode(HttpStatus.NO_CONTENT)
  confirmDeviceSwitchAccountKey(
    @Req() request: Request,
    @Body() body: DeviceSwitchAccountKeyProofDto,
  ): Promise<void> {
    return this.auth.confirmDeviceSwitchAccountKey(requestActor(request), body);
  }

  @Get("device-switch/manifest")
  @UseGuards(AuthGuard)
  deviceSwitchManifest(@Req() request: Request): Promise<Record<string, unknown>> {
    return this.auth.deviceSwitchManifest(requestActor(request));
  }

  @Post("device-switch/cancel")
  @UseGuards(AuthGuard)
  @HttpCode(HttpStatus.NO_CONTENT)
  cancelDeviceSwitch(@Req() request: Request): Promise<void> {
    return this.auth.cancelDeviceSwitch(requestActor(request));
  }

  @Post("device-switch/complete")
  @UseGuards(AuthGuard)
  @HttpCode(HttpStatus.OK)
  completeDeviceSwitch(
    @Req() request: Request,
    @Body() body: DeviceSwitchCompleteDto,
  ): Promise<Record<string, unknown>> {
    return this.auth.completeDeviceSwitch(requestActor(request), body);
  }

  @Get("totp/status")
  @UseGuards(AuthGuard)
  totpStatus(@Req() request: Request): Promise<Record<string, unknown>> {
    return this.auth.totpStatus(requestActor(request));
  }

  @Post("totp/setup")
  @UseGuards(AuthGuard)
  @HttpCode(HttpStatus.OK)
  beginTotpSetup(@Req() request: Request, @Body() body: TotpSetupDto): Promise<Record<string, unknown>> {
    return this.auth.beginTotpSetup(requestActor(request), body);
  }

  @Post("totp/setup/confirm")
  @UseGuards(AuthGuard)
  @HttpCode(HttpStatus.OK)
  confirmTotpSetup(@Req() request: Request, @Body() body: TotpCodeDto): Promise<Record<string, unknown>> {
    return this.auth.confirmTotpSetup(requestActor(request), body);
  }

  @Delete("totp/setup")
  @UseGuards(AuthGuard)
  @HttpCode(HttpStatus.NO_CONTENT)
  cancelTotpSetup(@Req() request: Request): Promise<void> {
    return this.auth.cancelTotpSetup(requestActor(request));
  }

  @Post("totp/disable")
  @UseGuards(AuthGuard)
  @HttpCode(HttpStatus.NO_CONTENT)
  disableTotp(@Req() request: Request, @Body() body: TotpDisableDto): Promise<void> {
    return this.auth.disableTotp(requestActor(request), body);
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

  @Post("password/change/start")
  @UseGuards(AuthGuard)
  @HttpCode(HttpStatus.OK)
  startPasswordChange(@Req() request: Request): Promise<Record<string, unknown>> {
    return this.auth.startPasswordChange(requestActor(request));
  }

  @Post("password/change/verify")
  @UseGuards(AuthGuard)
  @HttpCode(HttpStatus.NO_CONTENT)
  verifyPasswordChange(@Req() request: Request, @Body() body: PasswordChangeVerifyDto): Promise<void> {
    return this.auth.verifyPasswordChange(requestActor(request), body);
  }

  @Post("password/change/cancel")
  @UseGuards(AuthGuard)
  @HttpCode(HttpStatus.NO_CONTENT)
  cancelPasswordChange(@Req() request: Request, @Body() body: PasswordChangeChallengeDto): Promise<void> {
    return this.auth.cancelPasswordChange(requestActor(request), body);
  }

  @Post("password/change")
  @UseGuards(AuthGuard)
  @HttpCode(HttpStatus.OK)
  changePassword(@Req() request: Request, @Body() body: ChangePasswordDto): Promise<Record<string, unknown>> {
    return this.auth.changePassword(requestActor(request), body);
  }

  @Post("password/reset/check")
  @HttpCode(HttpStatus.OK)
  async checkPasswordResetEmail(@Body() request: PasswordResetRequestDto): Promise<{ exists: boolean }> {
    return { exists: await this.auth.passwordResetEmailExists(request) };
  }

  @Post("password/reset/request")
  @HttpCode(HttpStatus.OK)
  async requestPasswordReset(@Body() request: PasswordResetRequestDto): Promise<Record<string, string>> {
    await this.auth.requestPasswordReset(request);
    return { message: "Reset code queued for delivery." };
  }

  @Post("password/reset/verify")
  @HttpCode(HttpStatus.OK)
  async verifyPasswordResetCode(@Body() request: PasswordResetVerifyDto): Promise<Record<string, string>> {
    if (!(await this.auth.verifyPasswordResetCode(request))) {
      throw badRequest("RESET_CODE_INVALID", "Mã OTP không đúng, đã hết hạn hoặc đã được thay thế. Hãy dùng mã mới nhất.");
    }
    return { message: "Reset code verified." };
  }

  @Post("password/reset/confirm")
  @HttpCode(HttpStatus.OK)
  async confirmPasswordReset(@Body() request: PasswordResetConfirmDto): Promise<Record<string, string>> {
    if (!(await this.auth.confirmPasswordReset(request))) {
      throw badRequest("RESET_CODE_INVALID", "Mã OTP không đúng, đã hết hạn hoặc đã được thay thế. Hãy dùng mã mới nhất.");
    }
    return { message: "Password changed. Please sign in again." };
  }
}
